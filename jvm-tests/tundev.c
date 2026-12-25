/* Test only: a TUN interface of the PC (root) for the JVM tests. gcc -shared -fPIC -I$JAVA_HOME/include -I$JAVA_HOME/include/linux */
#include <jni.h>
#include <arpa/inet.h>
#include <fcntl.h>
#include <linux/if.h>
#include <linux/if_tun.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <unistd.h>

static void addr(struct ifreq *r, const char *a) { struct sockaddr_in *s = (struct sockaddr_in *) &r->ifr_addr; memset(s, 0, sizeof *s); s->sin_family = AF_INET; inet_pton(AF_INET, a, &s->sin_addr); }

/* interface with [ip]/24; returns its descriptor or -1 */
JNIEXPORT jint JNICALL Java_com_ajkvpn_kh_core_TunDev_open(JNIEnv *e, jclass c, jstring name, jstring ip, jint mtu) {
    const char *n = (*e)->GetStringUTFChars(e, name, 0), *a = (*e)->GetStringUTFChars(e, ip, 0);
    struct ifreq r; memset(&r, 0, sizeof r); strncpy(r.ifr_name, n, IFNAMSIZ - 1);
    int fd = open("/dev/net/tun", O_RDWR | O_CLOEXEC), s = socket(AF_INET, SOCK_DGRAM, 0), ok = fd >= 0;
    r.ifr_flags = IFF_TUN | IFF_NO_PI; ok = ok && ioctl(fd, TUNSETIFF, &r) >= 0;
    addr(&r, a); ok = ok && ioctl(s, SIOCSIFADDR, &r) >= 0;
    addr(&r, "255.255.255.0"); ok = ok && ioctl(s, SIOCSIFNETMASK, &r) >= 0;
    r.ifr_mtu = mtu; ok = ok && ioctl(s, SIOCSIFMTU, &r) >= 0;
    r.ifr_flags = IFF_UP | IFF_RUNNING; ok = ok && ioctl(s, SIOCSIFFLAGS, &r) >= 0;
    close(s); if (!ok && fd >= 0) { close(fd); fd = -1; }
    return fd;
}
JNIEXPORT void JNICALL Java_com_ajkvpn_kh_core_TunDev_close(JNIEnv *e, jclass c, jint fd) { close(fd); }
