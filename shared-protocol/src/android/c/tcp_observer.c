#include <errno.h>
#include <jni.h>
#include <linux/sockios.h>
#include <linux/tcp.h>
#include <netinet/in.h>
#include <stddef.h>
#include <sys/ioctl.h>
#include <sys/socket.h>

// Check the Kotlin parser's UAPI offsets on each compiled ABI.
#define CHECK(member, off, width) \
    _Static_assert(offsetof(struct tcp_info, member) == (off) && \
        sizeof(((struct tcp_info *)0)->member) == (width), "tcp_info: " #member)
CHECK(tcpi_state, 0, 1);
CHECK(tcpi_retransmits, 2, 1);
CHECK(tcpi_probes, 3, 1);
CHECK(tcpi_backoff, 4, 1);
CHECK(tcpi_rto, 8, 4);
CHECK(tcpi_snd_mss, 16, 4);
CHECK(tcpi_rcv_mss, 20, 4);
CHECK(tcpi_unacked, 24, 4);
CHECK(tcpi_lost, 32, 4);
CHECK(tcpi_retrans, 36, 4);
CHECK(tcpi_rtt, 68, 4);
CHECK(tcpi_rttvar, 72, 4);
CHECK(tcpi_snd_ssthresh, 76, 4);
CHECK(tcpi_snd_cwnd, 80, 4);
CHECK(tcpi_rcv_space, 96, 4);
CHECK(tcpi_total_retrans, 100, 4);
CHECK(tcpi_bytes_acked, 120, 8);
CHECK(tcpi_bytes_received, 128, 8);
CHECK(tcpi_notsent_bytes, 144, 4);
CHECK(tcpi_rwnd_limited, 176, 8);
CHECK(tcpi_sndbuf_limited, 184, 8);
CHECK(tcpi_bytes_retrans, 208, 8);
CHECK(tcpi_snd_wnd, 228, 4);

static int queue_bytes(int fd, unsigned long request) {
    int bytes = 0;
    return ioctl(fd, request, &bytes) == 0 ? bytes : -errno;
}

JNIEXPORT jint JNICALL Java_dev_tvlink_diagnostics_AppTcpDiagnostics_nativeSnapshot(
        JNIEnv *env, jclass cls, jint fd, jbyteArray raw, jintArray queues) {
    (void) cls;
    jbyte bytes[256];
    socklen_t len = sizeof(bytes);
    if ((*env)->GetArrayLength(env, raw) != sizeof(bytes) || (*env)->GetArrayLength(env, queues) != 4) return -EINVAL;
    int size = getsockopt(fd, IPPROTO_TCP, TCP_INFO, bytes, &len) == 0 ? (int) len : -errno;
    if (size > (int) sizeof(bytes)) size = -EOVERFLOW;
    if (size > 0) (*env)->SetByteArrayRegion(env, raw, 0, size, bytes);

    int sndbuf = 0;
    socklen_t sndbuf_len = sizeof(sndbuf);
    int limit = getsockopt(fd, SOL_SOCKET, SO_SNDBUF, &sndbuf, &sndbuf_len) == 0
        ? (sndbuf_len == sizeof(sndbuf) ? sndbuf : -EOVERFLOW) : -errno;
    jint values[] = { queue_bytes(fd, SIOCOUTQ), queue_bytes(fd, SIOCINQ), queue_bytes(fd, SIOCOUTQNSD), limit };
    (*env)->SetIntArrayRegion(env, queues, 0, 4, values);
    return size;
}
