/*
 * DualPane 3DS 探针 —— 第一步：只验带宽，不解码、不显示画面
 *
 * 目的：量出这台 3DS 的 Wi-Fi 到底能拉多少路 MJPEG、能到多少帧。
 * 这是整条「3DS 实机当副屏」路线的生死判据：带宽不够，后面双屏、输入、手柄映射全是空谈。
 *
 * 用法：把 HOST_IP 改成主机 IP，编成 .3dsx 装进 3DS，跑起来看 avg rate / window fps。
 * 构建见同目录 README.md。
 *
 * 注意：本文件没有在本仓库的 Windows 环境下编译过（那台机器没装 devkitPro），
 *       API 用法按 libctru 常规写法，第一次 make 若报错请按报错改。
 */

#include <3ds.h>
#include <stdio.h>
#include <string.h>
#include <stdlib.h>
#include <malloc.h>
#include <netinet/in.h>
#include <arpa/inet.h>
#include <sys/socket.h>
#include <sys/types.h>
#include <unistd.h>

/* ===== 改这里 ===== */
#define HOST_IP    "192.168.1.8"   /* 主机（跑 DualPane 的那台 Android）的局域网 IP */
#define HOST_PORT  8080
#define STREAM_SID "3ds.top"       /* 先只拉一路。双屏实测时改成 3ds.bottom 再跑一遍 */
#define MAX_FPS    10              /* 让主机把帧率压到 10：3DS 的 802.11b/g 扛不住 30 */
/* ================== */

#define SOC_BUFFERSIZE (0x100000)
#define RECV_CHUNK     8192

static u32 *socBuf;

/* ---------- MJPEG 分界符统计：--dpframe ---------- */
static const char MARK[] = "--dpframe";
#define MARK_LEN ((int)(sizeof(MARK) - 1))
static int markPos = 0;
static int frames = 0;      /* 累计帧数 */
static int winFrames = 0;   /* 窗口内帧数 */

static void scanMark(const unsigned char *buf, int n) {
    for (int i = 0; i < n; i++) {
        if (buf[i] == (unsigned char) MARK[markPos]) {
            markPos++;
            if (markPos == MARK_LEN) {
                frames++;
                winFrames++;
                markPos = 0;
            }
        } else {
            markPos = (buf[i] == (unsigned char) MARK[0]) ? 1 : 0;
        }
    }
}

static int tcpConnect(void) {
    struct sockaddr_in sa;
    memset(&sa, 0, sizeof sa);
    sa.sin_family = AF_INET;
    sa.sin_port = htons(HOST_PORT);
    sa.sin_addr.s_addr = inet_addr(HOST_IP);

    int s = socket(AF_INET, SOCK_STREAM, 0);
    if (s < 0) return -1;
    if (connect(s, (struct sockaddr *) &sa, (int) sizeof sa) < 0) {
        close(s);
        return -1;
    }
    return s;
}

int main(int argc, char **argv) {
    unsigned char *buf = NULL;   /* 提前声明并置 NULL：下面的 goto done 会 free 它 */
    int s = -1;

    gfxInitDefault();
    /* 上屏做文本控制台：够用，也不必碰 gfx 的图层与 VRAM */
    consoleInit(GFX_TOP, NULL);
    printf("\x1b[2J\x1b[H");
    printf("DualPane 3DS probe (bandwidth only)\n");
    printf("host %s:%d  sid %s  max_fps %d\n\n", HOST_IP, HOST_PORT, STREAM_SID, MAX_FPS);

    socBuf = (u32 *) memalign(0x1000, SOC_BUFFERSIZE);
    if (!socBuf) {
        printf("soc buffer alloc failed\n");
        goto done;
    }
    if (socInit(socBuf, SOC_BUFFERSIZE) != 0) {
        printf("socInit failed\n");
        goto done;
    }

    int s2 = tcpConnect();
    if (s2 < 0) {
        printf("connect failed: %s:%d\n", HOST_IP, HOST_PORT);
        printf("(确认主机 App 在跑、同一个 Wi-Fi、IP 没写错)\n");
        socExit();
        goto done;
    }
    s = s2;

    char req[320];
    int rl = snprintf(req, sizeof req,
                      "GET /stream?sid=%s&max_fps=%d&cid=3dsprobe HTTP/1.1\r\n"
                      "Host: %s\r\n"
                      "Connection: close\r\n"
                      "User-Agent: dp-3ds-probe\r\n\r\n",
                      STREAM_SID, MAX_FPS, HOST_IP);
    send(s, req, rl, 0);
    printf("connected, GET sent, waiting for stream...\n");

    buf = (unsigned char *) malloc(RECV_CHUNK);
    u64 t0 = osGetTime();
    u64 winT = t0;
    long long total = 0;
    long long winBytes = 0;
    int headerShown = 0;

    while (aptMainLoop()) {
        hidScanInput();
        u32 k = hidKeysDown();
        if (k & (KEY_START | KEY_B)) break;

        int n = recv(s, buf, RECV_CHUNK, 0);
        if (n <= 0) {
            printf("\nstream closed (recv=%d)\n", n);
            break;
        }
        total += n;
        winBytes += n;

        if (!headerShown) {
            /* 第一包里通常是 HTTP 响应头，打印状态行确认路由对不对（200 才对） */
            printf("HTTP: ");
            int lim = n > 180 ? 180 : n;
            for (int i = 0; i < lim; i++) {
                char c = (char) buf[i];
                if (c == '\r' || c == '\n') break;
                printf("%c", c);
            }
            printf("\n");
            headerShown = 1;
        }

        scanMark(buf, n);

        u64 now = osGetTime();
        if (now - winT >= 500) {
            int dt = (int) (now - winT);
            double secs = (now - t0) / 1000.0;
            double winSecs = dt / 1000.0;

            printf("\x1b[2J\x1b[H");
            printf("DualPane 3DS probe\n");
            printf("%s:%d  %s\n\n", HOST_IP, HOST_PORT, STREAM_SID);
            printf("total  : %lld B (%.1f KB) in %.1f s\n", total, total / 1024.0, secs);
            printf("avg    : %.1f kbps  (%.1f KB/s)\n",
                   total * 8.0 / 1000.0 / secs, total / 1024.0 / secs);
            printf("window : %d ms  ->  %.1f kbps  %d frames  %.1f fps\n",
                   dt, winBytes * 8.0 / 1000.0 / winSecs, winFrames,
                   winFrames / winSecs);
            printf("frames : %d total (--dpframe)\n\n", frames);
            printf("START / B  退出\n");

            winT = now;
            winBytes = 0;
            winFrames = 0;
        }
    }

    printf("\nbye. total %lld B, %d frames\n", total, frames);
    close(s);
    socExit();

    done:
    free(buf);
    free(socBuf);
    gfxExit();
    return 0;
}
