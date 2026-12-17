/* Host regression test for the SilverAPK user-space network bridge.
 * Build/run:
 *   cc -Wall -Wextra -pthread -I runtime/skernel \
 *      runtime/skernel/tests/net_bridge_test.c -o /tmp/net_bridge_test
 *   /tmp/net_bridge_test
 */
#include <assert.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <netinet/in.h>
#include <arpa/inet.h>
#include <unistd.h>

#include "net_bridge.h"

static const uint8_t DEV_MAC[6] = {0x02, 0x53, 0x4c, 0x56, 0x45, 0x00};
static const uint8_t GUEST_MAC[6] = {0x52, 0x54, 0x00, 0x12, 0x34, 0x56};
static const uint8_t GUEST_IP[4] = {10, 0, 2, 15};

static int test_resolve(void *ctx, const char *name, uint8_t ip[4]) {
    (void)ctx;
    if (strcmp(name, "example.test") == 0) {
        ip[0] = 1; ip[1] = 2; ip[2] = 3; ip[3] = 4;
        return 0;
    }
    if (strcmp(name, "localhost") == 0) {
        ip[0] = 127; ip[1] = 0; ip[2] = 0; ip[3] = 1;
        return 0;
    }
    return -1;
}

static uint16_t r16(const uint8_t *p) { return (uint16_t)((p[0] << 8) | p[1]); }
static uint32_t r32(const uint8_t *p) {
    return ((uint32_t)p[0] << 24) | ((uint32_t)p[1] << 16) | ((uint32_t)p[2] << 8) | (uint32_t)p[3];
}
static void w16(uint8_t *p, uint16_t v) { p[0] = (uint8_t)(v >> 8); p[1] = (uint8_t)v; }
static void w32(uint8_t *p, uint32_t v) {
    p[0] = (uint8_t)(v >> 24); p[1] = (uint8_t)(v >> 16);
    p[2] = (uint8_t)(v >> 8); p[3] = (uint8_t)v;
}

static uint16_t csum16(const uint8_t *data, size_t len, uint16_t seed) {
    uint32_t sum = seed;
    for (size_t i = 0; i + 1 < len; i += 2)
        sum += ((uint32_t)data[i] << 8) | data[i + 1];
    if (len & 1) sum += (uint32_t)data[len - 1] << 8;
    while (sum >> 16) sum = (sum & 0xFFFF) + (sum >> 16);
    return (uint16_t)~sum;
}

static size_t build_eth_ip(uint8_t *frame, const uint8_t src_ip[4], const uint8_t dst_ip[4],
                           uint8_t proto, const uint8_t *payload, size_t plen) {
    memset(frame, 0, 14 + 20);
    memcpy(frame, DEV_MAC, 6);
    memcpy(frame + 6, GUEST_MAC, 6);
    frame[12] = 0x08; frame[13] = 0x00;
    uint8_t *ip = frame + 14;
    ip[0] = 0x45;
    w16(ip + 2, (uint16_t)(20 + plen));
    w16(ip + 4, 0x1234);
    ip[8] = 64; ip[9] = proto;
    memcpy(ip + 12, src_ip, 4);
    memcpy(ip + 16, dst_ip, 4);
    w16(ip + 10, csum16(ip, 20, 0));
    memcpy(ip + 20, payload, plen);
    return 14 + 20 + plen;
}

static size_t build_tcp(uint8_t *frame, const uint8_t remote_ip[4], uint16_t src_port,
                        uint16_t dst_port, uint32_t seq, uint32_t ack, uint8_t flags,
                        uint16_t window, const uint8_t *payload, size_t plen) {
    uint8_t seg[1500];
    memset(seg, 0, 20);
    w16(seg, src_port);
    w16(seg + 2, dst_port);
    w32(seg + 4, seq);
    w32(seg + 8, ack);
    seg[12] = 0x50;
    seg[13] = flags;
    w16(seg + 14, window);
    if (plen) memcpy(seg + 20, payload, plen);
    uint8_t pseudo[12];
    memcpy(pseudo, GUEST_IP, 4);
    memcpy(pseudo + 4, remote_ip, 4);
    pseudo[8] = 0; pseudo[9] = 6;
    w16(pseudo + 10, (uint16_t)(20 + plen));
    uint32_t sum = 0;
    for (size_t i = 0; i < sizeof(pseudo); i += 2)
        sum += ((uint32_t)pseudo[i] << 8) | pseudo[i + 1];
    for (size_t i = 0; i + 1 < 20 + plen; i += 2)
        sum += ((uint32_t)seg[i] << 8) | seg[i + 1];
    if ((20 + plen) & 1) sum += (uint32_t)seg[20 + plen - 1] << 8;
    while (sum >> 16) sum = (sum & 0xFFFF) + (sum >> 16);
    w16(seg + 16, (uint16_t)~sum);
    return build_eth_ip(frame, GUEST_IP, remote_ip, 6, seg, 20 + plen);
}

static size_t build_udp(uint8_t *frame, const uint8_t remote_ip[4], uint16_t src_port,
                        uint16_t dst_port, const uint8_t *payload, size_t plen) {
    uint8_t seg[1500];
    w16(seg, src_port);
    w16(seg + 2, dst_port);
    w16(seg + 4, (uint16_t)(8 + plen));
    w16(seg + 6, 0);
    memcpy(seg + 8, payload, plen);
    return build_eth_ip(frame, GUEST_IP, remote_ip, 17, seg, 8 + plen);
}

static void *tcp_echo_thread(void *arg) {
    int fd = (int)(intptr_t)arg;
    char buf[2048];
    for (;;) {
        ssize_t n = recv(fd, buf, sizeof(buf), 0);
        if (n <= 0) break;
        ssize_t sent = 0;
        while (sent < n) {
            ssize_t w = send(fd, buf + sent, (size_t)(n - sent), 0);
            if (w <= 0) break;
            sent += w;
        }
    }
    close(fd);
    return NULL;
}

struct tcp_reply {
    int got_synack;
    uint32_t seq, ack;
    uint8_t flags;
    uint16_t src_port;
    uint8_t data[2048];
    size_t data_len;
};

static uint32_t add_bytes_be(uint32_t sum, const uint8_t *p, size_t len) {
    size_t i = 0;
    while (i + 1 < len) {
        sum += ((uint32_t)p[i] << 8) | p[i + 1];
        i += 2;
    }
    if (i < len) sum += (uint32_t)p[i] << 8;
    return sum;
}

static int checksum_ok(const uint8_t *p, size_t len) {
    uint32_t sum = add_bytes_be(0, p, len);
    while (sum >> 16) sum = (sum & 0xFFFF) + (sum >> 16);
    return sum == 0xFFFF;
}

static void verify_ipv4_checksums(const uint8_t *frame, size_t frame_len) {
    if (frame_len < 14 + 20 || frame[12] != 0x08 || frame[13] != 0x00) return;
    const uint8_t *ip = frame + 14;
    size_t ihl = (size_t)(ip[0] & 0x0F) * 4;
    assert(ihl >= 20 && 14 + ihl <= frame_len);
    assert(checksum_ok(ip, ihl));
    size_t total = (size_t)((ip[2] << 8) | ip[3]);
    assert(14 + total <= frame_len);
    if (ip[9] == 6 && total >= ihl + 20) {
        size_t tlen = total - ihl;
        uint8_t pseudo[12];
        memcpy(pseudo, ip + 12, 8);
        pseudo[8] = 0;
        pseudo[9] = 6;
        w16(pseudo + 10, (uint16_t)tlen);
        uint32_t sum = add_bytes_be(0, pseudo, 12);
        sum = add_bytes_be(sum, ip + ihl, tlen);
        while (sum >> 16) sum = (sum & 0xFFFF) + (sum >> 16);
        assert(sum == 0xFFFF);
    } else if (ip[9] == 17 && total >= ihl + 8) {
        size_t ulen = total - ihl;
        uint8_t pseudo[12];
        memcpy(pseudo, ip + 12, 8);
        pseudo[8] = 0;
        pseudo[9] = 17;
        w16(pseudo + 10, (uint16_t)ulen);
        uint32_t sum = add_bytes_be(0, pseudo, 12);
        sum = add_bytes_be(sum, ip + ihl, ulen);
        while (sum >> 16) sum = (sum & 0xFFFF) + (sum >> 16);
        assert(sum == 0xFFFF);
    } else if (ip[9] == 1 && total >= ihl) {
        assert(checksum_ok(ip + ihl, total - ihl));
    }
}

static void scan_tcp_replies(struct nb_queue *q, uint16_t dst_port, struct tcp_reply *rep) {
    while (q->count > 0) {
        struct nb_frame *f = nb_queue_peek(q);
        verify_ipv4_checksums(f->data, f->len);
        if (f->len >= 14 + 20 + 20 && f->data[12] == 0x08 && f->data[13] == 0x00 &&
            f->data[14 + 9] == 6) {
            const uint8_t *ip = f->data + 14;
            size_t ihl = (size_t)(ip[0] & 0x0F) * 4;
            const uint8_t *tcp = ip + ihl;
            uint16_t sport = r16(tcp);
            uint16_t dport = r16(tcp + 2);
            uint8_t flags = tcp[13];
            if (dport == dst_port) {
                size_t thl = (size_t)((tcp[12] >> 4) & 0x0F) * 4;
                size_t total = r16(ip + 2);
                size_t plen = total > ihl + thl ? total - ihl - thl : 0;
                if (!rep->got_synack && (flags & 0x12) == 0x12) {
                    rep->got_synack = 1;
                    rep->src_port = sport;
                    rep->seq = r32(tcp + 4);
                    rep->ack = r32(tcp + 8);
                } else if (plen > 0) {
                    if (rep->data_len + plen <= sizeof(rep->data)) {
                        memcpy(rep->data + rep->data_len, tcp + thl, plen);
                        rep->data_len += plen;
                    }
                    rep->src_port = sport;
                    rep->seq = r32(tcp + 4);
                    rep->ack = r32(tcp + 8);
                    rep->flags = flags;
                }
            }
        }
        nb_queue_pop(q);
    }
}


/* Every valid packet shape must survive truncation at every byte offset
   without reading past the frame or leaking flows into the queue. */
static void test_truncated_frames(void) {
    struct nb_dev dev;
    struct nb_queue queue;
    uint8_t frame[256];
    size_t n;

    /* ARP request for the gateway. */
    memset(frame, 0, sizeof(frame));
    memcpy(frame, "\xff\xff\xff\xff\xff\xff", 6);
    memcpy(frame + 6, GUEST_MAC, 6);
    frame[12] = 0x08; frame[13] = 0x06;
    uint8_t *arp = frame + 14;
    w16(arp, 1); w16(arp + 2, 0x0800); arp[4] = 6; arp[5] = 4; w16(arp + 6, 1);
    memcpy(arp + 8, GUEST_MAC, 6);
    memcpy(arp + 14, GUEST_IP, 4);
    memcpy(arp + 24, "\x0a\x00\x02\x02", 4);
    n = 42;
    for (size_t len = 0; len <= n; len++) {
        nb_init(&dev, DEV_MAC, test_resolve, NULL);
        nb_queue_init(&queue);
        nb_input(&dev, frame, len, &queue);
        nb_poll(&dev, nb_monotonic_ms(), &queue);
        while (nb_queue_peek(&queue)) nb_queue_pop(&queue);
    }

    /* ICMP echo request. */
    uint8_t icmp[8] = {8, 0, 0, 0, 0, 1, 0, 1};
    n = build_eth_ip(frame, GUEST_IP, (const uint8_t *)"\x0a\x00\x02\x02", 1, icmp, sizeof(icmp));
    for (size_t len = 0; len <= n; len++) {
        nb_init(&dev, DEV_MAC, test_resolve, NULL);
        nb_queue_init(&queue);
        nb_input(&dev, frame, len, &queue);
        nb_poll(&dev, nb_monotonic_ms(), &queue);
        while (nb_queue_peek(&queue)) nb_queue_pop(&queue);
    }

    /* DNS A query for example.test to the virtual DNS server. */
    uint8_t dns[64];
    size_t dpos = 0;
    memset(dns, 0, sizeof(dns));
    w16(dns + 0, 0x1234); w16(dns + 2, 0x0100); w16(dns + 4, 1);
    dpos = 12;
    dns[dpos++] = 7; memcpy(dns + dpos, "example", 7); dpos += 7;
    dns[dpos++] = 4; memcpy(dns + dpos, "test", 4); dpos += 4;
    dns[dpos++] = 0;
    w16(dns + dpos, 1); w16(dns + dpos + 2, 1); dpos += 4;
    n = build_udp(frame, (const uint8_t *)"\x0a\x00\x02\x03", 53000, 53, dns, dpos);
    for (size_t len = 0; len <= n; len++) {
        nb_init(&dev, DEV_MAC, test_resolve, NULL);
        nb_queue_init(&queue);
        nb_input(&dev, frame, len, &queue);
        nb_poll(&dev, nb_monotonic_ms(), &queue);
        while (nb_queue_peek(&queue)) nb_queue_pop(&queue);
    }
    printf("truncated frame robustness ok\n");
}

int main(void) {
    struct nb_dev *dev = calloc(1, sizeof(*dev));
    struct nb_queue queue;
    assert(dev);
    nb_queue_init(&queue);
    nb_init(dev, DEV_MAC, test_resolve, NULL);

    /* 1. ARP reply for the virtual gateway. */
    uint8_t frame[1500];
    memset(frame, 0, 42);
    memcpy(frame, DEV_MAC, 6);
    memcpy(frame + 6, GUEST_MAC, 6);
    frame[12] = 0x08; frame[13] = 0x06;
    uint8_t *arp = frame + 14;
    w16(arp, 1); w16(arp + 2, 0x0800); arp[4] = 6; arp[5] = 4;
    w16(arp + 6, 1);
    memcpy(arp + 8, GUEST_MAC, 6);
    uint8_t gw[4] = {10, 0, 2, 2};
    memcpy(arp + 14, GUEST_IP, 4);
    memcpy(arp + 24, gw, 4);
    nb_input(dev, frame, 42, &queue);
    struct nb_frame *rf = nb_queue_peek(&queue);
    assert(rf && rf->len >= 42);
    assert(rf->data[12] == 0x08 && rf->data[13] == 0x06);
    const uint8_t *rarp = rf->data + 14;
    assert(r16(rarp + 6) == 2);
    assert(memcmp(rarp + 8, DEV_MAC, 6) == 0);
    assert(memcmp(rarp + 14, gw, 4) == 0);
    assert(memcmp(rarp + 18, GUEST_MAC, 6) == 0);
    assert(memcmp(rarp + 24, GUEST_IP, 4) == 0);
    nb_queue_pop(&queue);
    printf("ARP reply ok\n");

    /* 2. ICMP echo reply. */
    uint8_t icmp[16];
    icmp[0] = 8; icmp[1] = 0; w16(icmp + 2, 0); w16(icmp + 4, 0x4242); w16(icmp + 6, 7);
    memcpy(icmp + 8, "pingdata", 8);
    w16(icmp + 2, csum16(icmp, sizeof(icmp), 0));
    uint8_t target[4] = {8, 8, 8, 8};
    size_t flen = build_eth_ip(frame, GUEST_IP, target, 1, icmp, sizeof(icmp));
    nb_input(dev, frame, flen, &queue);
    rf = nb_queue_peek(&queue);
    assert(rf);
    verify_ipv4_checksums(rf->data, rf->len);
    const uint8_t *ip = rf->data + 14;
    assert(ip[9] == 1);
    assert(memcmp(ip + 12, target, 4) == 0);
    const uint8_t *ricmp = ip + 20;
    assert(ricmp[0] == 0 && ricmp[1] == 0);
    assert(r16(ricmp + 4) == 0x4242 && r16(ricmp + 6) == 7);
    assert(memcmp(ricmp + 8, "pingdata", 8) == 0);
    nb_queue_pop(&queue);
    printf("ICMP echo reply ok\n");

    /* 3. DNS A query for example.test -> 1.2.3.4. */
    uint8_t dns[64];
    memset(dns, 0, sizeof(dns));
    w16(dns, 0xBEEF); w16(dns + 2, 0x0100); w16(dns + 4, 1);
    size_t p = 12;
    dns[p++] = 7; memcpy(dns + p, "example", 7); p += 7;
    dns[p++] = 4; memcpy(dns + p, "test", 4); p += 4;
    dns[p++] = 0;
    w16(dns + p, 1); p += 2; w16(dns + p, 1); p += 2;
    size_t dlen = p;
    uint8_t dns_ip[4] = {10, 0, 2, 3};
    flen = build_udp(frame, dns_ip, 53000, 53, dns, dlen);
    nb_input(dev, frame, flen, &queue);
    rf = nb_queue_peek(&queue);
    assert(rf);
    verify_ipv4_checksums(rf->data, rf->len);
    ip = rf->data + 14;
    assert(ip[9] == 17);
    const uint8_t *udp = ip + 20;
    assert(r16(udp) == 53 && r16(udp + 2) == 53000);
    const uint8_t *resp = udp + 8;
    size_t resp_len = r16(udp + 4) - 8;
    assert(resp_len > dlen);
    assert(r16(resp) == 0xBEEF);
    assert((resp[3] & 0x0F) == 0); /* RCODE success */
    assert(r16(resp + 6) == 1);    /* ANCOUNT */
    assert(resp[resp_len - 4] == 1 && resp[resp_len - 3] == 2 &&
           resp[resp_len - 2] == 3 && resp[resp_len - 1] == 4);
    nb_queue_pop(&queue);
    printf("DNS A reply ok\n");

    /* 4. TCP proxy through a real host loopback echo server. */
    int listen_fd = socket(AF_INET, SOCK_STREAM, 0);
    assert(listen_fd >= 0);
    struct sockaddr_in sa;
    memset(&sa, 0, sizeof(sa));
    sa.sin_family = AF_INET;
    sa.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    sa.sin_port = 0;
    assert(bind(listen_fd, (struct sockaddr *)&sa, sizeof(sa)) == 0);
    assert(listen(listen_fd, 4) == 0);
    socklen_t salen = sizeof(sa);
    assert(getsockname(listen_fd, (struct sockaddr *)&sa, &salen) == 0);
    uint16_t server_port = ntohs(sa.sin_port);
    uint8_t loop_ip[4] = {127, 0, 0, 1};
    uint16_t guest_port = 40000;
    uint32_t guest_seq = 1000;
    flen = build_tcp(frame, loop_ip, guest_port, server_port, guest_seq, 0, 0x02, 8192, NULL, 0);
    nb_input(dev, frame, flen, &queue);
    struct tcp_reply rep;
    int got_synack = 0;
    for (int i = 0; i < 500 && !got_synack; i++) {
        nb_poll(dev, nb_monotonic_ms(), &queue);
        memset(&rep, 0, sizeof(rep));
        scan_tcp_replies(&queue, guest_port, &rep);
        if (rep.got_synack) got_synack = 1;
        else usleep(1000);
    }
    assert(got_synack);
    assert(rep.ack == guest_seq + 1);
    uint32_t server_seq = rep.seq + 1;
    /* Accept the loopback connection. */
    int conn_fd = accept(listen_fd, NULL, NULL);
    assert(conn_fd >= 0);
    pthread_t echo_thread;
    assert(pthread_create(&echo_thread, NULL, tcp_echo_thread, (void *)(intptr_t)conn_fd) == 0);
    /* ACK the SYN-ACK. */
    flen = build_tcp(frame, loop_ip, guest_port, server_port, guest_seq + 1, server_seq, 0x10,
                     8192, NULL, 0);
    nb_input(dev, frame, flen, &queue);
    /* Send application data (odd-sized to cover checksum tail padding). */
    char message[892];
    for (int i = 0; i < 891; i++) message[i] = (char)('A' + (i % 26));
    message[891] = '\0';
    flen = build_tcp(frame, loop_ip, guest_port, server_port, guest_seq + 1, server_seq, 0x18,
                     8192, (const uint8_t *)message, strlen(message));
    nb_input(dev, frame, flen, &queue);
    struct tcp_reply received;
    memset(&received, 0, sizeof(received));
    received.seq = server_seq;
    received.ack = guest_seq + 1;
    uint32_t guest_next = guest_seq + 1 + (uint32_t)strlen(message);
    for (int i = 0; i < 1000 && received.data_len < strlen(message); i++) {
        nb_poll(dev, nb_monotonic_ms(), &queue);
        memset(&rep, 0, sizeof(rep));
        scan_tcp_replies(&queue, guest_port, &rep);
        if (rep.data_len) {
            assert(received.data_len + rep.data_len <= sizeof(received.data));
            memcpy(received.data + received.data_len, rep.data, rep.data_len);
            received.data_len += rep.data_len;
            received.seq = rep.seq;
            received.ack = rep.seq + (uint32_t)rep.data_len;
            /* ACK the delivered bytes back to the bridge. */
            flen = build_tcp(frame, loop_ip, guest_port, rep.src_port, guest_next,
                             received.ack, 0x10, 8192, NULL, 0);
            nb_input(dev, frame, flen, &queue);
        }
        if (received.data_len < strlen(message)) usleep(1000);
    }
    assert(received.data_len == strlen(message));
    assert(memcmp(received.data, message, strlen(message)) == 0);
    /* Guest FIN; the echo thread sees EOF, closes, and the bridge closes too. */
    flen = build_tcp(frame, loop_ip, guest_port, server_port,
                     guest_next, received.ack, 0x11, 8192, NULL, 0);
    nb_input(dev, frame, flen, &queue);
    int got_fin = 0;
    for (int i = 0; i < 200 && !got_fin; i++) {
        nb_poll(dev, nb_monotonic_ms(), &queue);
        while (queue.count > 0) {
            rf = nb_queue_peek(&queue);
            verify_ipv4_checksums(rf->data, rf->len);
            if (rf->len >= 14 + 20 + 20 && rf->data[14 + 9] == 6) {
                const uint8_t *ip = rf->data + 14;
                size_t ihl = (size_t)(ip[0] & 0x0F) * 4;
                const uint8_t *tcp = ip + ihl;
                if (((tcp[2] << 8) | tcp[3]) == guest_port && (tcp[13] & 0x01)) got_fin = 1;
            }
            nb_queue_pop(&queue);
        }
        if (!got_fin) usleep(1000);
    }
    assert(got_fin);
    pthread_join(echo_thread, NULL);
    close(listen_fd);
    printf("TCP proxy echo + FIN close ok\n");

    /* 5. UDP relay through a real host loopback UDP echo server. */
    int udp_fd = socket(AF_INET, SOCK_DGRAM, 0);
    assert(udp_fd >= 0);
    memset(&sa, 0, sizeof(sa));
    sa.sin_family = AF_INET;
    sa.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    sa.sin_port = 0;
    assert(bind(udp_fd, (struct sockaddr *)&sa, sizeof(sa)) == 0);
    salen = sizeof(sa);
    assert(getsockname(udp_fd, (struct sockaddr *)&sa, &salen) == 0);
    uint16_t udp_port = ntohs(sa.sin_port);
    const uint8_t datagram[] = "udp-hello";
    flen = build_udp(frame, loop_ip, 5555, udp_port, datagram, sizeof(datagram) - 1);
    nb_input(dev, frame, flen, &queue);
    nb_queue_init(&queue);
    for (int i = 0; i < 100; i++) {
        /* Host receives guest datagram and echoes it back. */
        struct sockaddr_in peer;
        socklen_t plen = sizeof(peer);
        uint8_t buf[256];
        ssize_t n = recvfrom(udp_fd, buf, sizeof(buf), MSG_DONTWAIT,
                             (struct sockaddr *)&peer, &plen);
        if (n > 0) {
            assert(n == (ssize_t)(sizeof(datagram) - 1));
            assert(memcmp(buf, datagram, (size_t)n) == 0);
            assert(sendto(udp_fd, buf, (size_t)n, 0, (struct sockaddr *)&peer, plen) == n);
            break;
        }
        usleep(1000);
    }
    int got_udp = 0;
    for (int i = 0; i < 100 && !got_udp; i++) {
        nb_poll(dev, nb_monotonic_ms(), &queue);
        while (queue.count > 0) {
            rf = nb_queue_peek(&queue);
            verify_ipv4_checksums(rf->data, rf->len);
            ip = rf->data + 14;
            if (rf->len >= 14 + 20 + 8 && ip[9] == 17) {
                const uint8_t *u = ip + 20;
                if (r16(u) == udp_port && r16(u + 2) == 5555) {
                    assert(r16(u + 4) == 8 + (sizeof(datagram) - 1));
                    assert(memcmp(u + 8, datagram, sizeof(datagram) - 1) == 0);
                    got_udp = 1;
                }
            }
            nb_queue_pop(&queue);
        }
        if (!got_udp) usleep(1000);
    }
    assert(got_udp);
    close(udp_fd);
    printf("UDP relay echo ok\n");

    printf("net_bridge tests passed\n");
    free(dev);
    test_truncated_frames();
    return 0;
}
