/* LanCast —— OBS 局域网直推（输出插件）
 *
 * 角色：本插件只做发送端（Windows OBS / Termux-Linux OBS 通用）。
 * 接收端是安卓大屏 APP（只收）。
 *
 * 数据路径（严格满足"只经过输出内存"）：
 *   OBS 编码器 -> encoded_packet 回调（内存里的 H.264 帧）
 *     -> 1) 写入命名共享内存槽（供同机任意进程读取，零落盘）
 *     -> 2) 写入线程内环形缓冲（8 槽 x 1MB，满则丢最旧）
 *     -> 3) 发送线程从环形缓冲取帧，TCP 直连大屏 APP
 *   全程不落盘、不二次编码、不监听端口。
 *
 * 协议：每帧 = 32 字节头 + 裸 H.264 Annex-B 数据（一次 write）。
 *
 * 作者 / Author：沈诗淳（xxjsynjd） <https://github.com/xxjsynjd>
 * 主页 / 跨平台 ID：信息技术疑难解答 · 项目：CamStream / LanCast / OBS-Studio-For-Termux
 */

#define WIN32_LEAN_AND_MEAN
#define NOMINMAX
#include <obs-module.h>
#include <obs-output.h>
#include <obs-frontend-api.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>

#ifdef _WIN32
#include <windows.h>
#include <winsock2.h>
#include <ws2tcpip.h>
typedef SOCKET lc_sock;
#define lc_close closesocket
#define LC_INVALID INVALID_SOCKET
#else
#include <unistd.h>
#include <sys/socket.h>
#include <sys/types.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <netdb.h>
#include <arpa/inet.h>
#include <fcntl.h>
#include <errno.h>
#include <pthread.h>
#include <sys/mman.h>
typedef int lc_sock;
#define lc_close close
#define LC_INVALID (-1)
#endif

#define LC_DISC_PORT 15998
#define LC_GUARD_PORT 15997
#define LC_MAX_DEV 16

#define LC_SLOTS 64
#define LC_SLOT_BYTES (1024 * 1024)
#define LC_SHM_BYTES (1024 * 1024)

#pragma pack(push, 1)
typedef struct {
	uint32_t magic;      /* 'LCST' */
	uint8_t ver;         /* 1 */
	uint8_t type;        /* 1 = h264 */
	uint8_t flags;       /* bit0 keyframe */
	uint8_t rsv;
	uint32_t frame_id;
	uint32_t frame_size;
	uint16_t width;
	uint16_t height;
	uint8_t fps;
	uint8_t rsv2;
	uint64_t pts;
	uint16_t rsv3;
} lc_hdr; /* 32 字节 */
#pragma pack(pop)

typedef struct {
	uint64_t seq;
	uint32_t type;
	uint32_t size;
	uint8_t flags;
	uint8_t pad[3];
	uint16_t w, h;
	uint32_t fps;
	uint64_t pts;
	uint8_t data[LC_SLOT_BYTES];
} lc_slot;

typedef struct {
	char name[48];
	char ip[24];
	long port;
} lc_dev;

typedef struct {
	char ip[64];
	long port;
	char shm_name[64];
	bool use_shm;
	bool verbose;
	bool audio;
	bool sent_csd;
	uint32_t audio_sr, audio_ch;

	obs_output_t *output;
	lc_sock sock;
	bool connected;
	bool active;

	lc_slot *ring;
	uint64_t rd_seq;
	uint32_t wr_idx;
	uint64_t wr_seq;

	void *ring_lock;
	void *ring_cond;

	void *shm;            /* 命名共享内存基址 */
	uint64_t shm_seq;     /* 外部可见的序号，写到共享槽尾部 */

	volatile bool thread_run;
	void *thread;         /* pthread_t / HANDLE */

	lc_dev devs[LC_MAX_DEV];
	int ndev;
	obs_data_t *settings;

	uint64_t total_bytes;
	uint32_t frames;
	uint32_t dropped;
	uint32_t width, height, fps;
} lc_ctx;

/* ---------------------------------------------------------------- 平台锁 */

#ifdef _WIN32
static void *lc_lock_new(void) { CRITICAL_SECTION *c = malloc(sizeof *c); InitializeCriticalSection(c); return c; }
static void lc_lock_free(void *l) { DeleteCriticalSection((CRITICAL_SECTION *)l); free(l); }
static void lc_lock(void *l) { EnterCriticalSection((CRITICAL_SECTION *)l); }
static void lc_unlock(void *l) { LeaveCriticalSection((CRITICAL_SECTION *)l); }
static void *lc_cond_new(void) { return CreateEventA(NULL, FALSE, FALSE, NULL); }
static void lc_cond_free(void *c) { CloseHandle((HANDLE)c); }
static void lc_cond_wait(void *c, void *l) { LeaveCriticalSection((CRITICAL_SECTION *)l); WaitForSingleObject((HANDLE)c, 5); EnterCriticalSection((CRITICAL_SECTION *)l); }
static void lc_cond_signal(void *c) { SetEvent((HANDLE)c); }
#else
static void *lc_lock_new(void) { pthread_mutex_t *m = malloc(sizeof *m); pthread_mutex_init(m, NULL); return m; }
static void lc_lock_free(void *l) { pthread_mutex_destroy((pthread_mutex_t *)l); free(l); }
static void lc_lock(void *l) { pthread_mutex_lock((pthread_mutex_t *)l); }
static void lc_unlock(void *l) { pthread_mutex_unlock((pthread_mutex_t *)l); }
static void *lc_cond_new(void) { pthread_cond_t *c = malloc(sizeof *c); pthread_cond_init(c, NULL); return c; }
static void lc_cond_free(void *c) { pthread_cond_destroy((pthread_cond_t *)c); free(c); }
static void lc_cond_wait(void *c, void *l)
{
	struct timespec ts;
	clock_gettime(CLOCK_REALTIME, &ts);
	ts.tv_nsec += 5 * 1000000L;
	if (ts.tv_nsec >= 1000000000L) { ts.tv_sec++; ts.tv_nsec -= 1000000000L; }
	pthread_cond_timedwait((pthread_cond_t *)c, (pthread_mutex_t *)l, &ts);
}
static void lc_cond_signal(void *c) { pthread_cond_signal((pthread_cond_t *)c); }
#endif

/* ------------------------------------------------------------ 共享内存 */

static void *lc_shm_open(const char *name, size_t bytes)
{
#ifdef _WIN32
	HANDLE h = CreateFileMappingA(INVALID_HANDLE_VALUE, NULL,
				      PAGE_READWRITE, 0, (DWORD)bytes, name);
	if (!h) return NULL;
	void *p = MapViewOfFile(h, FILE_MAP_ALL_ACCESS, 0, 0, bytes);
	if (!p) CloseHandle(h);
	return p;
#elif defined(__ANDROID__)
	/* bionic 把 shm_open 的声明压在 API>=23 且又被 SDK 等级屏蔽，Termux 的 clang 看不到。
	   这里退化为匿名映射：帧依旧只在内存，只是跨进程镜像失效，不影响 TCP 直推。 */
	(void)name;
	void *pa = mmap(NULL, bytes, PROT_READ | PROT_WRITE,
			MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
	return (pa == MAP_FAILED) ? NULL : pa;
#else
	int fd = shm_open(name[0] == '/' ? name : "/lancast", O_CREAT | O_RDWR, 0666);
	if (fd < 0) return NULL;
	if (ftruncate(fd, (off_t)bytes) != 0) { /* 尽量预分配，失败不致命 */ }
	void *p = mmap(NULL, bytes, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
	close(fd);
	return (p == MAP_FAILED) ? NULL : p;
#endif
}

/* ------------------------------------------------------------ 局域网发现 */


static void lc_set_nonblock(lc_sock s)
{
#ifdef _WIN32
	unsigned long one = 1;
	ioctlsocket(s, FIONBIO, &one);
#else
	int fl = fcntl(s, F_GETFL, 0);
	fcntl(s, F_SETFL, fl | O_NONBLOCK);
#endif
}

static void lc_sleep_ms(int ms)
{
#ifdef _WIN32
	Sleep(ms);
#else
	usleep(ms * 1000);
#endif
}

/* 广播 LANCAST? 到 15998，收两秒应答：LANCAST_OK|名字|IP|端口 */
static int lc_discover(lc_ctx *c)
{
#ifdef _WIN32
	WSADATA w;
	WSAStartup(MAKEWORD(2, 2), &w);
#endif
	c->ndev = 0;
	lc_sock s = socket(AF_INET, SOCK_DGRAM, 0);
	if (s == LC_INVALID)
		return 0;
	int one = 1;
	setsockopt(s, SOL_SOCKET, SO_BROADCAST, (const char *)&one, sizeof one);
	struct sockaddr_in to;
	memset(&to, 0, sizeof to);
	to.sin_family = AF_INET;
	to.sin_port = htons(LC_DISC_PORT);
	to.sin_addr.s_addr = 0xFFFFFFFFu;
	const char *msg = "LANCAST?";
	sendto(s, msg, (int)strlen(msg), 0, (struct sockaddr *)&to, sizeof to);

	lc_set_nonblock(s);
	char buf[300];
	int loops = 0;
	while (loops < 200 && c->ndev < LC_MAX_DEV) {
		struct sockaddr_in from;
		int fl = sizeof from;
		int n = recvfrom(s, buf, sizeof buf - 1, 0, (struct sockaddr *)&from, &fl);
		if (n <= 0) {
			lc_sleep_ms(10);
			loops++;
			continue;
		}
		buf[n] = 0;
		if (strncmp(buf, "LANCAST_OK", 10) != 0)
			continue;
		char name[48] = "", ip[24] = "";
		long port = 15999;
		char *t = buf + 10;
		if (*t == '|')
			t++;
		sscanf(t, "%47[^|]|%23[^|]|%ld", name, ip, &port);
		if (!ip[0])
			snprintf(ip, sizeof ip, "%s", inet_ntoa(from.sin_addr));
		int dup = 0;
		for (int i = 0; i < c->ndev; i++)
			if (strcmp(c->devs[i].ip, ip) == 0)
				dup = 1;
		if (dup)
			continue;
		lc_dev *d = &c->devs[c->ndev++];
		snprintf(d->name, sizeof d->name, "%s", name[0] ? name : ip);
		snprintf(d->ip, sizeof d->ip, "%s", ip);
		d->port = port;
		blog(LOG_INFO, "[lancast] 发现接收端 %s (%s:%ld)", d->name, d->ip, d->port);
	}
	lc_close(s);
	return c->ndev;
}

/* ------------------------------------------------------------ 守护配对 */

/* 向目标机的守护 APP 申请授权：GUARD? → GUARD_NEED → GUARD_OK / GUARD_DENY
   返回 1=已授权 0=被拒 -1=无守护或超时 */
static int lc_pair(lc_ctx *c, int wait_ms, const char *ip_override)
{
#ifdef _WIN32
	WSADATA w;
	WSAStartup(MAKEWORD(2, 2), &w);
#endif
	const char *ip = (ip_override && ip_override[0]) ? ip_override : c->ip;
	if (!ip[0])
		return -1;
	lc_sock s = socket(AF_INET, SOCK_DGRAM, 0);
	if (s == LC_INVALID)
		return -1;
	struct sockaddr_in to;
	memset(&to, 0, sizeof to);
	to.sin_family = AF_INET;
	to.sin_port = htons(LC_GUARD_PORT);
	if (inet_pton(AF_INET, ip, &to.sin_addr) != 1) {
		struct hostent *he = gethostbyname(ip);
		if (!he) {
			lc_close(s);
			return -1;
		}
		memcpy(&to.sin_addr, he->h_addr, 4);
	}
	const char *msg = "GUARD?";
	sendto(s, msg, (int)strlen(msg), 0, (struct sockaddr *)&to, sizeof to);
	lc_set_nonblock(s);

	int need = 0, result = -1;
	char buf[128];
	int waited = 0;
	while (waited < wait_ms) {
		int fl = sizeof to;
		int n = recvfrom(s, buf, sizeof buf - 1, 0, (struct sockaddr *)&to, &fl);
		if (n > 0) {
			buf[n] = 0;
			if (strncmp(buf, "GUARD_NEED", 10) == 0) {
				need = 1;
				blog(LOG_INFO, "[lancast] 守护要求验证锁屏密码，等待用户在平板上确认");
			} else if (strncmp(buf, "GUARD_OK", 8) == 0) {
				result = 1;
				break;
			} else if (strncmp(buf, "GUARD_DENY", 10) == 0) {
				result = 0;
				break;
			}
		}
		lc_sleep_ms(20);
		waited += 20;
	}
	lc_close(s);
	if (!need && result < 0)
		return -1; /* 没守护，不必拦 */
	return result;
}

/* ---------------------------------------------------------------- 发送 */


static bool lc_connect(lc_ctx *c)
{
#ifdef _WIN32
	static bool wsa_once = false;
	if (!wsa_once) {
		WSADATA w;
		WSAStartup(MAKEWORD(2, 2), &w);
		wsa_once = true;
	}
#endif
	struct sockaddr_in sa;
	memset(&sa, 0, sizeof sa);
	sa.sin_family = AF_INET;
	sa.sin_port = htons((uint16_t)c->port);
	if (inet_pton(AF_INET, c->ip, &sa.sin_addr) != 1) {
		struct hostent *he = gethostbyname(c->ip);
		if (!he) return false;
		memcpy(&sa.sin_addr, he->h_addr, 4);
	}
	lc_sock s = socket(AF_INET, SOCK_STREAM, 0);
	if (s == LC_INVALID) return false;
	int one = 1, bufsz = 4 * 1024 * 1024;
	setsockopt(s, IPPROTO_TCP, TCP_NODELAY, (const char *)&one, sizeof one);
	setsockopt(s, SOL_SOCKET, SO_SNDBUF, (const char *)&bufsz, sizeof bufsz);
	if (connect(s, (struct sockaddr *)&sa, sizeof sa) != 0) {
		lc_close(s);
		return false;
	}
	c->sock = s;
	c->connected = true;
	return true;
}

static void lc_disconnect(lc_ctx *c)
{
	if (c->connected) {
		lc_close(c->sock);
		c->connected = false;
	}
}

static bool lc_write_all(lc_ctx *c, const uint8_t *buf, size_t len)
{
	while (len) {
		ssize_t n = send(c->sock, (const char *)buf, (int)len, 0);
		if (n <= 0) {
			c->connected = false;
			return false;
		}
		buf += n;
		len -= (size_t)n;
	}
	return true;
}

/* ---------------------------------------------------------------- 入队 */

/* type: 1=视频帧 2=视频配置(SPS/PPS) 3=音频帧(AAC/ADTS) 4=音频配置(ASC) */
static void lc_enqueue(lc_ctx *c, uint32_t type, const uint8_t *data, size_t size,
		       uint64_t pts, bool key, uint16_t w, uint16_t h)
{
	lc_lock(c->ring_lock);
	if (c->wr_seq - c->rd_seq >= LC_SLOTS) {
		c->rd_seq++;
		c->dropped++;
	}
	lc_slot *s = &c->ring[c->wr_idx];
	s->seq = c->wr_seq;
	s->type = type;
	s->size = (uint32_t)(size > LC_SLOT_BYTES ? LC_SLOT_BYTES : size);
	s->flags = key ? 1 : 0;
	s->w = w;
	s->h = h;
	s->fps = c->fps;
	s->pts = pts;
	memcpy(s->data, data, s->size);
	c->wr_idx = (c->wr_idx + 1) % LC_SLOTS;
	c->wr_seq++;
	lc_cond_signal(c->ring_cond);
	lc_unlock(c->ring_lock);
}

/* ---------------------------------------------------------------- 线程 */

static void lc_worker(lc_ctx *c)
{
	uint32_t fid = 0;
	while (c->thread_run) {
		lc_lock(c->ring_lock);
		if (c->wr_seq == c->rd_seq) {
			lc_cond_wait(c->ring_cond, c->ring_lock);
			lc_unlock(c->ring_lock);
			continue;
		}
		while (c->rd_seq < c->wr_seq) {
			lc_slot *s = &c->ring[c->rd_seq % LC_SLOTS];
			lc_hdr h;
			memset(&h, 0, sizeof h);
			h.magic = 0x5453434Cu; /* 'LCST' little-endian */
			h.ver = 1;
			h.type = (uint8_t)s->type;
			h.flags = s->flags;
			h.frame_id = fid++;
			h.frame_size = s->size;
			h.width = s->w;
			h.height = s->h;
			h.fps = (uint8_t)s->fps;
			h.pts = s->pts;
			lc_unlock(c->ring_lock);
			if (!c->connected) {
				if (!lc_connect(c)) {
					lc_lock(c->ring_lock);
					c->dropped += (uint32_t)(c->wr_seq - c->rd_seq);
					c->rd_seq = c->wr_seq;
					lc_unlock(c->ring_lock);
					break;
				}
			}
			if (lc_write_all(c, (uint8_t *)&h, sizeof h) &&
			    lc_write_all(c, s->data, s->size)) {
				c->total_bytes += sizeof h + s->size;
				c->frames++;
			}
			lc_lock(c->ring_lock);
			c->rd_seq++;
		}
		lc_unlock(c->ring_lock);
	}
}

#ifdef _WIN32
static DWORD WINAPI lc_thread_entry(LPVOID p) { lc_worker((lc_ctx *)p); return 0; }
#else
static void *lc_thread_entry(void *p) { lc_worker((lc_ctx *)p); return NULL; }
#endif

static void lc_thread_start(lc_ctx *c)
{
	c->thread_run = true;
#ifdef _WIN32
	c->thread = CreateThread(NULL, 0, lc_thread_entry, c, 0, NULL);
#else
	pthread_t *t = malloc(sizeof *t);
	pthread_create(t, NULL, lc_thread_entry, c);
	c->thread = t;
#endif
}

static void lc_thread_stop(lc_ctx *c)
{
	c->thread_run = false;
	lc_lock(c->ring_lock);
	lc_cond_signal(c->ring_cond);
	lc_unlock(c->ring_lock);
#ifdef _WIN32
	if (c->thread) { WaitForSingleObject((HANDLE)c->thread, 2000); CloseHandle((HANDLE)c->thread); }
#else
	if (c->thread) { pthread_join(*(pthread_t *)c->thread, NULL); free(c->thread); }
#endif
	c->thread = NULL;
}

/* ------------------------------------------------------- OBS 输出回调 */

static const char *lc_get_name(void *unused)
{
	UNUSED_PARAMETER(unused);
	return "LanCast 局域网直推（H.264 + AAC）";
}

static void *lc_create(obs_data_t *settings, obs_output_t *output)
{
	lc_ctx *c = bzalloc(sizeof *c);
	c->ring = bzalloc(sizeof(lc_slot) * LC_SLOTS);
	c->ring_lock = lc_lock_new();
	c->ring_cond = lc_cond_new();
	c->port = 15999;
	c->output = output;
	c->settings = settings;
	obs_data_set_default_int(settings, "port", 15999);
	obs_data_set_default_bool(settings, "shm", true);
	obs_data_set_default_bool(settings, "audio", true);
	obs_data_set_default_string(settings, "shm_name", "LanCastFrame");
	blog(LOG_INFO, "[lancast] create, ring=%u bytes", (unsigned)(sizeof(lc_slot) * LC_SLOTS));
	return c;
}

static void lc_destroy(void *data)
{
	lc_ctx *c = data;
	if (c->active) {
		lc_thread_stop(c);
		lc_disconnect(c);
	}
	lc_lock_free(c->ring_lock);
	lc_cond_free(c->ring_cond);
#if defined(_WIN32)
	if (c->shm) UnmapViewOfFile(c->shm);
#else
	if (c->shm) munmap(c->shm, LC_SHM_BYTES);
#endif
	bfree(c->ring);
	bfree(c);
}

static void lc_update(void *data, obs_data_t *settings)
{
	lc_ctx *c = data;
	const char *tg = obs_data_get_string(settings, "target");
	const char *ip = (tg && tg[0]) ? tg : obs_data_get_string(settings, "ip");
	snprintf(c->ip, sizeof c->ip, "%s", ip ? ip : "");
	if (ip && ip[0]) {
		for (int i = 0; i < c->ndev; i++)
			if (strcmp(c->devs[i].ip, ip) == 0)
				c->port = c->devs[i].port;
	}
	c->port = (long)obs_data_get_int(settings, "port");
	c->use_shm = obs_data_get_bool(settings, "shm");
	const char *sn = obs_data_get_string(settings, "shm_name");
	if (sn && *sn)
		snprintf(c->shm_name, sizeof c->shm_name, "%s", sn);
	c->audio = obs_data_get_bool(settings, "audio");
}

static bool lc_start(void *data)
{
	lc_ctx *c = data;

	if (!c->ip[0]) {
		blog(LOG_ERROR, "[lancast] 未填大屏 IP");
		return false;
	}
	if (!obs_output_can_begin_data_capture(c->output, 0))
		return false;
	if (!obs_output_initialize_encoders(c->output, 0))
		return false;

	c->rd_seq = 0;
	c->wr_seq = 0;
	c->wr_idx = 0;
	c->frames = 0;
	c->total_bytes = 0;
	c->dropped = 0;
	c->sent_csd = false;

	struct obs_video_info ovi;
	if (obs_get_video_info(&ovi)) {
		c->width = ovi.base_width;
		c->height = ovi.base_height;
		c->fps = (uint32_t)(ovi.fps_den ? (ovi.fps_num / ovi.fps_den) : 30);
	}

	obs_encoder_t *e = obs_output_get_video_encoder(c->output);
	if (e) {
		uint32_t ew = obs_encoder_get_width(e), eh = obs_encoder_get_height(e);
		if (ew && eh) {
			c->width = ew;
			c->height = eh;
		}
		uint8_t *extra = NULL;
		size_t extra_size = 0;
		if (obs_encoder_get_extra_data(e, &extra, &extra_size) && extra && extra_size) {
			lc_enqueue(c, 2, extra, extra_size, 0, true, (uint16_t)c->width,
				   (uint16_t)c->height);
		}
	}

	if (c->audio) {
		obs_encoder_t *ae = obs_output_get_audio_encoder(c->output, 0);
		if (ae) {
			uint8_t *aex = NULL;
			size_t aex_size = 0;
			if (obs_encoder_get_extra_data(ae, &aex, &aex_size) && aex && aex_size)
				lc_enqueue(c, 4, aex, aex_size, 0, true, 0, 0);
			blog(LOG_INFO, "[lancast] 音频通路已开");
		} else {
			blog(LOG_WARNING, "[lancast] 没拿到音频编码器，本次只推画面");
		}
	}

	if (c->use_shm && !c->shm) {
		c->shm = lc_shm_open(c->shm_name, LC_SHM_BYTES);
		if (c->shm)
			blog(LOG_INFO, "[lancast] 共享内存 %s 已映射", c->shm_name);
		else
			blog(LOG_WARNING, "[lancast] 共享内存映射失败 %s", c->shm_name);
	}

	if (!lc_connect(c))
		blog(LOG_WARNING, "[lancast] 首次连不上 %s:%ld，先开始编码、后台自动重连", c->ip, c->port);
	/* 兜底：extradata 取不到时，按 OBS 音频设置自己拼 AudioSpecificConfig(LC) */
	if (c->audio) {
		struct obs_audio_info ai;
		if (obs_get_audio_info(&ai)) {
			static const int srt[13] = {96000, 88200, 64000, 48000, 44100, 32000,
						    24000, 22050, 16000, 12000, 11025, 8000, 7350};
			int sf = 3;
			for (int i = 0; i < 13; i++)
				if (srt[i] == ai.samples_per_sec) sf = i;
			uint8_t asc[2];
			asc[0] = (uint8_t)((2 << 3) | (sf >> 1));
			asc[1] = (uint8_t)(((sf & 1) << 7) | (2 << 3));
			lc_enqueue(c, 4, asc, sizeof asc, 0, true, 0, 0);
			blog(LOG_INFO, "[lancast] 兜底 ASC 已入队（%d Hz 立体声 LC）", ai.samples_per_sec);
		}
	}

	lc_thread_start(c);
	if (!obs_output_begin_data_capture(c->output, 0)) {
		lc_thread_stop(c);
		lc_disconnect(c);
		return false;
	}
	c->active = true;
	blog(LOG_INFO, "[lancast] 开始直推 -> %s:%ld (%ux%u@%u)", c->ip, c->port,
	     c->width, c->height, c->fps);
	return true;
}

static void lc_stop(void *data, uint64_t ts)
{
	lc_ctx *c = data;
	UNUSED_PARAMETER(ts);
	if (!c->active) return;
	obs_output_end_data_capture(c->output);
	lc_thread_stop(c);
	lc_disconnect(c);
	c->active = false;
	blog(LOG_INFO, "[lancast] 停止，发 %u 帧 / %.1f MB / 丢 %u",
	     c->frames, c->total_bytes / 1048576.0, c->dropped);
}

static void lc_encoded(void *data, struct encoder_packet *pkt)
{
	lc_ctx *c = data;
	if (!pkt || !pkt->data || !pkt->size)
		return;

	/* 音频：ADTS 裸帧直接进队列，和视频走同一条 TCP、同一个 worker */
	if (pkt->type == OBS_ENCODER_AUDIO) {
		if (!c->audio)
			return;
		lc_enqueue(c, 3, pkt->data, pkt->size, (uint64_t)pkt->pts, false, 0, 0);
		return;
	}
	if (pkt->type != OBS_ENCODER_VIDEO)
		return;

	/* 首个关键帧里把 SPS+PPS 抽出来当 csd 发一次（extradata 不可靠） */
	if (pkt->keyframe && !c->sent_csd) {
		size_t sps = 0, pps_end = 0;
		for (size_t i = 0; i + 4 < pkt->size; i++) {
			if (pkt->data[i] == 0 && pkt->data[i + 1] == 0 && pkt->data[i + 2] == 1) {
				int t = pkt->data[i + 3] & 0x1f;
				if (t == 7 && !sps) sps = i;
				else if (t == 8 && sps) {
					pps_end = i; /* 8 之后的下一个 NAL 起点 */
					break;
				}
			}
		}
		if (pps_end > sps && pps_end <= pkt->size) {
			lc_enqueue(c, 2, pkt->data + sps, pps_end - sps, 0, true,
				   (uint16_t)c->width, (uint16_t)c->height);
			c->sent_csd = true;
			blog(LOG_INFO, "[lancast] 关键帧抽出 csd %zu 字节", pps_end - sps);
		}
	}

	/* 1) 命名共享内存：外部进程可零成本读最近一帧（只镜像视频） */
	if (c->shm) {
		uint8_t *p = c->shm;
		uint64_t *seq = (uint64_t *)p;
		*seq = 0; /* 写中标记 */
		uint32_t *meta = (uint32_t *)(p + 8);
		uint8_t *body = p + 32;
		size_t n = pkt->size > LC_SHM_BYTES - 32 ? LC_SHM_BYTES - 32 : pkt->size;
		memcpy(body, pkt->data, n);
		meta[0] = (uint32_t)n;
		meta[1] = pkt->keyframe ? 1u : 0u;
		meta[2] = c->width;
		meta[3] = c->height;
		*seq = c->shm_seq + 1;
		c->shm_seq++;
	}

	/* 2) 环形缓冲 */
	lc_enqueue(c, 1, pkt->data, pkt->size, (uint64_t)pkt->pts, pkt->keyframe,
		   (uint16_t)c->width, (uint16_t)c->height);
}

static uint64_t lc_bytes(void *data)
{
	lc_ctx *c = data;
	return c->total_bytes;
}

static int lc_dropped(void *data)
{
	lc_ctx *c = data;
	return (int)c->dropped;
}

/* --------------------------------------------------------------- 属性页 */

static bool lc_scan_clicked(obs_properties_t *props, obs_property_t *prop, void *data)
{
	UNUSED_PARAMETER(prop);
	lc_ctx *c = data;
	lc_discover(c);
	obs_property_t *list = obs_properties_get(props, "target");
	if (list) {
		obs_property_list_clear(list);
		obs_property_list_add_string(list, "（手动填 IP）", "");
		for (int i = 0; i < c->ndev; i++)
			obs_property_list_add_string(list,
						     c->devs[i].name[0] ? c->devs[i].name
									: c->devs[i].ip,
						     c->devs[i].ip);
	}
	blog(LOG_INFO, "[lancast] 扫描完成，%d 台", c->ndev);
	return true;
}

static bool lc_pair_clicked(obs_properties_t *props, obs_property_t *prop, void *data)
{
	UNUSED_PARAMETER(prop);
	lc_ctx *c = data;
	int r = lc_pair(c, 20000, NULL);
	const char *txt = (r == 1)   ? "已授权（锁屏验证通过）"
			  : (r == 0) ? "被拒绝"
				     : "目标机上没装/没开守护，已跳过验证";
	if (c->settings)
		obs_data_set_string(c->settings, "pair_status", txt);
	blog(LOG_INFO, "[lancast] 配对结果：%s", txt);
	return true;
}

static obs_properties_t *lc_props(void *data)
{
	lc_ctx *c = data;
	obs_properties_t *p = obs_properties_create();
	obs_properties_add_text(p, "ip", "大屏 IP（安卓接收端地址）", OBS_TEXT_DEFAULT);
	obs_properties_add_list(p, "target", "发现的接收端（选中即用）", OBS_COMBO_TYPE_LIST,
				OBS_COMBO_FORMAT_STRING);
#if LIBOBS_API_MAJOR_VER >= 30
	obs_properties_add_button2(p, "scan", "扫描局域网接收端", lc_scan_clicked, data);
	obs_properties_add_button2(p, "pair", "申请授权（弹平板锁屏验证）", lc_pair_clicked, data);
	obs_properties_add_text(p, "pair_status", "授权状态", OBS_TEXT_INFO);
#else
	obs_properties_add_button(p, "scan", "扫描局域网接收端", lc_scan_clicked);
#endif
	obs_properties_add_int(p, "port", "端口（APP 默认 15999）", 1, 65535, 1);
	obs_properties_add_bool(p, "audio", "同时传音频（AAC，与画面同一条连接）");
	obs_properties_add_bool(p, "shm", "把最近一帧镜像到命名共享内存");
	obs_properties_add_text(p, "shm_name", "共享内存名（Windows 全局对象 / POSIX 名字）",
				OBS_TEXT_DEFAULT);
	return p;
}

static void lc_defaults(obs_data_t *s)
{
	obs_data_set_default_string(s, "ip", "");
	obs_data_set_default_string(s, "target", "");
	obs_data_set_default_string(s, "pair_status", "未申请（需平板装 LanGuard 守护）");
	obs_data_set_default_int(s, "port", 15999);
	obs_data_set_default_bool(s, "shm", true);
	obs_data_set_default_bool(s, "audio", true);
	obs_data_set_default_string(s, "shm_name", "LanCastFrame");
}

/* ------------------------------------------------- 前端入口（工具菜单项） */
/* OBS 30 之后「录像类型」只剩「标准」「自定义输出(FFmpeg)」两项，第三方 output
 * 在设置界面里根本没有入口。这里绕开设置：注册一个工具菜单项，点一下就用主画面
 * 现场建一套 lancast_h264 输出，点第二下停。 */
static obs_output_t *lc_ui_out;
static obs_encoder_t *lc_ui_venc;
static obs_encoder_t *lc_ui_aenc;
static bool lc_ui_running;

static void lc_ui_release(void)
{
	if (lc_ui_out) {
		obs_output_release(lc_ui_out);
		lc_ui_out = NULL;
	}
	if (lc_ui_venc) {
		obs_encoder_release(lc_ui_venc);
		lc_ui_venc = NULL;
	}
	if (lc_ui_aenc) {
		obs_encoder_release(lc_ui_aenc);
		lc_ui_aenc = NULL;
	}
}

static bool lc_ui_target(char *ip, size_t ip_len, long *port)
{
	const char *home = getenv("HOME");
	char path[256];
	FILE *f;
	char line[64];

	if (!home || !*home)
		return false;
	snprintf(path, sizeof path, "%s/.config/obs-studio/plugins/lancast/target", home);
	f = fopen(path, "r");
	if (!f)
		return false;
	if (fgets(line, sizeof line, f)) {
		char a[24] = "";
		long p = 0;
		if (sscanf(line, "%23[^:]:%ld", a, &p) >= 1 && a[0]) {
			snprintf(ip, ip_len, "%s", a);
			if (p > 0 && p < 65536)
				*port = p;
			fclose(f);
			blog(LOG_INFO, "[lancast] 采用固定目标 %s:%ld（来自 target 文件）", ip, *port);
			return true;
		}
	}
	fclose(f);
	return false;
}

static bool lc_ui_start(void)
{
	lc_ctx *probe = bzalloc(sizeof *probe);
	char ip[24] = "";
	long port = 15999;

	/* 1) 先看你钉死的目标，2) 再去广播里找 */
	if (!lc_ui_target(ip, sizeof ip, &port)) {
		lc_discover(probe);
		for (int i = 0; i < probe->ndev; i++)
			blog(LOG_INFO, "[lancast] 发现接收端：%s %s:%ld", probe->devs[i].name,
			     probe->devs[i].ip, probe->devs[i].port);
		if (probe->ndev > 0) {
			snprintf(ip, sizeof ip, "%s", probe->devs[0].ip);
			port = probe->devs[0].port;
		}
	}
	bfree(probe);
	if (!ip[0]) {
		blog(LOG_ERROR, "[lancast] 局域网里没发现接收端（15998 广播无应答）");
		return false;
	}

	obs_data_t *vs = obs_data_create();
	obs_data_set_int(vs, "bitrate", 2500);
	obs_data_set_string(vs, "rate_control", "CBR");
	obs_data_set_int(vs, "keyint_sec", 1);
	obs_data_set_string(vs, "preset", "ultrafast");
	obs_data_set_string(vs, "profile", "high");
	lc_ui_venc = obs_video_encoder_create("obs_x264", "lancast_v", vs, NULL);
	obs_data_release(vs);
	if (!lc_ui_venc) {
		blog(LOG_ERROR, "[lancast] 建不出 x264 编码器");
		return false;
	}
	/* 平板 7.5G 内存，取流那路已经吃到 1.3G；这里降到 960x540 再编，别去抢内存 */
	obs_encoder_set_scaled_size(lc_ui_venc, 960, 540);
	obs_encoder_set_video(lc_ui_venc, obs_get_video());

	/* 音频：ffmpeg_aac 编 OBS 的混音总线（桌面音频 + 麦克风），和画面同一条 TCP */
	lc_ui_aenc = NULL;
	{
		obs_data_t *as = obs_data_create();
		obs_data_set_int(as, "bitrate", 128);
		lc_ui_aenc = obs_audio_encoder_create("ffmpeg_aac", "lancast_a", as, 0, NULL);
		obs_data_release(as);
		if (lc_ui_aenc) {
			obs_encoder_set_audio(lc_ui_aenc, obs_get_audio());
			blog(LOG_INFO, "[lancast] 音频编码器就绪：ffmpeg_aac 128k");
		} else {
			blog(LOG_WARNING, "[lancast] ffmpeg_aac 建不出来，只推画面");
		}
	}

	obs_data_t *os = obs_data_create();
	obs_data_set_string(os, "ip", ip);
	obs_data_set_int(os, "port", port);
	obs_data_set_bool(os, "audio", true);
	lc_ui_out = obs_output_create("lancast_h264", "lancast_ui", os, NULL);
	if (lc_ui_out)
		obs_output_update(lc_ui_out, os); /* 显式下发 settings：create 不保证会回调 update */
	obs_data_release(os);
	if (!lc_ui_out) {
		blog(LOG_ERROR, "[lancast] 建不出 lancast_h264 输出");
		lc_ui_release();
		return false;
	}

	obs_output_set_video_encoder(lc_ui_out, lc_ui_venc);
	if (lc_ui_aenc)
		obs_output_set_audio_encoder(lc_ui_out, lc_ui_aenc, 0);

	if (!obs_output_start(lc_ui_out)) {
		blog(LOG_ERROR, "[lancast] 启动失败 -> %s:%ld", ip, port);
		lc_ui_release();
		return false;
	}
	lc_ui_running = true;
	blog(LOG_INFO, "[lancast] 工具菜单：开始投屏 -> %s:%ld", ip, port);
	return true;
}

static void lc_ui_stop(void)
{
	if (!lc_ui_running)
		return;
	obs_output_stop(lc_ui_out);
	lc_ui_release();
	lc_ui_running = false;
	blog(LOG_INFO, "[lancast] 工具菜单：停止投屏");
}

/* 读 ~/.config/obs-studio/plugins/lancast/<name> 是否存在（用于 autostart 开关） */
static bool lc_flag(const char *name)
{
	char path[512];
	const char *home = getenv("HOME");
	if (!home) return false;
	snprintf(path, sizeof path, "%s/.config/obs-studio/plugins/lancast/%s", home, name);
	FILE *f = fopen(path, "rb");
	if (!f) return false;
	fclose(f);
	return true;
}

static void lc_ui_menu_cb(void *private_data)
{
	UNUSED_PARAMETER(private_data);
	if (lc_ui_running)
		lc_ui_stop();
	else
		lc_ui_start();
}

static void lc_frontend_event(enum obs_frontend_event event, void *private_data)
{
	UNUSED_PARAMETER(private_data);
	if (event == OBS_FRONTEND_EVENT_FINISHED_LOADING) {
		obs_frontend_add_tools_menu_item("投屏到大屏（LanCast）", lc_ui_menu_cb, NULL);
		if (lc_flag("autostart")) {
			blog(LOG_INFO, "[lancast] 检测到 autostart 标记，自动开始投屏");
			if (!lc_ui_start())
				blog(LOG_WARNING, "[lancast] autostart 启动失败");
		}
	}
}

struct obs_output_info lancast_h264_info = {
	.id = "lancast_h264",
	.flags = OBS_OUTPUT_VIDEO | OBS_OUTPUT_AUDIO | OBS_OUTPUT_ENCODED,
	.get_name = lc_get_name,
	.create = lc_create,
	.destroy = lc_destroy,
	.start = lc_start,
	.stop = lc_stop,
	.encoded_packet = lc_encoded,
	.update = lc_update,
	.get_defaults = lc_defaults,
	.get_properties = lc_props,
	.get_total_bytes = lc_bytes,
	.get_dropped_frames = lc_dropped,
	.encoded_video_codecs = "h264",
	.encoded_audio_codecs = "aac",
	.protocols = "file",
};

EXPORT void obs_module_set_pointer(obs_module_t *module);
EXPORT uint32_t obs_module_ver(void);
EXPORT const char *obs_module_name(void);
EXPORT const char *obs_module_description(void);

EXPORT void obs_module_set_pointer(obs_module_t *module) { UNUSED_PARAMETER(module); }
EXPORT uint32_t obs_module_ver(void) { return LIBOBS_API_VER; }
EXPORT const char *obs_module_name(void) { return "LanCast"; }
EXPORT const char *obs_module_description(void) { return "OBS 局域网直推（输出插件）"; }

bool obs_module_load(void)
{
	obs_register_output(&lancast_h264_info);
	obs_frontend_add_event_callback(lc_frontend_event, NULL);
	blog(LOG_INFO, "[lancast] module loaded (output: lancast_h264，工具菜单将出现「投屏到大屏」)");
	return true;
}
