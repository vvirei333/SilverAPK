/*
 * net_bridge — user-space Ethernet/IPv4 endpoint for SilverAPK's emulated
 * virtio-net device.
 *
 * The native Silver `net_driver` drives a modern virtio-net PCI function and
 * the native `net_server` runs smoltcp on top of it.  An Android app sandbox
 * cannot open /dev/net/tun or raw sockets, so the host bridge translates the
 * guest's Ethernet frames to ordinary host sockets:
 *
 *   ARP   -> answers for the virtual gateway / DNS addresses
 *   ICMP  -> answers echo requests (synthetic reachability)
 *   DNS   -> resolves A queries through a host resolver callback
 *   TCP   -> per-connection proxy to an unprivileged host TCP socket
 *   UDP   -> per-flow relay to an unprivileged host UDP socket
 *
 * This file has no Android dependencies so it can be compiled and exercised
 * on a normal Linux host (see tests/net_bridge_test.c).
 */
#ifndef SILVERAPK_NET_BRIDGE_H
#define SILVERAPK_NET_BRIDGE_H

#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <netdb.h>
#include <netinet/in.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <sys/types.h>
#include <time.h>
#include <unistd.h>

#define NB_MAX_FRAME 1536
#define NB_QUEUE_CAP 64
#define NB_MAX_TCP 8
#define NB_MAX_UDP 8
#define NB_MSS 1460

struct nb_frame {
    uint16_t len;
    uint8_t data[NB_MAX_FRAME];
};

struct nb_queue {
    int head;
    int count;
    struct nb_frame frames[NB_QUEUE_CAP];
};

static inline void nb_queue_init(struct nb_queue *q) {
    q->head = 0;
    q->count = 0;
}

static inline int nb_queue_push(struct nb_queue *q, const uint8_t *data, size_t len) {
    if (len == 0 || len > NB_MAX_FRAME) return -1;
    if (q->count == NB_QUEUE_CAP) {
        /* Drop the oldest frame so a stalled guest never pins the queue. */
        q->head = (q->head + 1) % NB_QUEUE_CAP;
        q->count--;
    }
    int index = (q->head + q->count) % NB_QUEUE_CAP;
    q->frames[index].len = (uint16_t)len;
    memcpy(q->frames[index].data, data, len);
    q->count++;
    return 0;
}

static inline struct nb_frame *nb_queue_peek(struct nb_queue *q) {
    if (q->count == 0) return NULL;
    return &q->frames[q->head];
}

static inline void nb_queue_pop(struct nb_queue *q) {
    if (q->count == 0) return;
    q->head = (q->head + 1) % NB_QUEUE_CAP;
    q->count--;
}

typedef int (*nb_resolve_fn)(void *ctx, const char *name, uint8_t ip[4]);

struct nb_tcp_flow {
    uint8_t used;
    uint8_t state; /* 0 free, 1 connecting, 2 established, 3 fin-wait */
    uint8_t remote_ip[4];
    uint16_t local_port;  /* guest ephemeral port */
    uint16_t remote_port;
    int fd;
    uint32_t guest_isn;
    uint32_t rcv_nxt;
    uint32_t snd_una;
    uint32_t snd_nxt;
    uint32_t our_isn;
    uint16_t peer_window;
    uint8_t guest_fin;
    uint8_t host_eof;
    uint8_t fin_sent;
    uint8_t fin_acked;
    uint8_t txbuf[8192];
    uint16_t tx_len;
    uint8_t rxbuf[16384];
    uint16_t rx_len;
    uint64_t last_ms;
};

struct nb_udp_flow {
    uint8_t used;
    uint8_t remote_ip[4];
    uint16_t local_port;
    uint16_t remote_port;
    int fd;
    uint64_t last_ms;
};

struct nb_dev {
    uint8_t mac[6];
    uint8_t guest_mac[6];
    uint8_t guest_ip[4];
    uint8_t gateway_ip[4];
    uint8_t dns_ip[4];
    uint16_t ip_id;
    uint32_t rng;
    uint64_t now_ms;
    nb_resolve_fn resolve;
    void *resolve_ctx;
    struct nb_tcp_flow tcp[NB_MAX_TCP];
    struct nb_udp_flow udp[NB_MAX_UDP];
};

/* Wire-order helpers: Ethernet/ARP/IPv4/ICMP/UDP/TCP/DNS fields are big-endian. */
static uint16_t nb_rd16(const uint8_t *p) {
    return (uint16_t)(((uint16_t)p[0] << 8) | (uint16_t)p[1]);
}

static uint32_t nb_rd32(const uint8_t *p) {
    return ((uint32_t)p[0] << 24) | ((uint32_t)p[1] << 16) | ((uint32_t)p[2] << 8) |
           (uint32_t)p[3];
}

static void nb_wr16(uint8_t *p, uint16_t v) {
    p[0] = (uint8_t)(v >> 8);
    p[1] = (uint8_t)(v & 0xFF);
}

static void nb_wr32(uint8_t *p, uint32_t v) {
    p[0] = (uint8_t)((v >> 24) & 0xFF);
    p[1] = (uint8_t)((v >> 16) & 0xFF);
    p[2] = (uint8_t)((v >> 8) & 0xFF);
    p[3] = (uint8_t)(v & 0xFF);
}

static uint32_t nb_rng_next(struct nb_dev *dev) {
    uint32_t x = dev->rng ? dev->rng : 0x12345678u;
    x ^= x << 13;
    x ^= x >> 17;
    x ^= x << 5;
    dev->rng = x;
    return x;
}

static uint32_t nb_sum(const uint8_t *data, size_t len, uint32_t sum) {
    size_t i = 0;
    while (i + 1 < len) {
        sum += ((uint32_t)data[i] << 8) | (uint32_t)data[i + 1];
        i += 2;
    }
    if (i < len) sum += (uint32_t)data[i] << 8;
    return sum;
}

static uint16_t nb_sum_finish(uint32_t sum) {
    while (sum >> 16) sum = (sum & 0xFFFFu) + (sum >> 16);
    return (uint16_t)~sum;
}

static uint16_t nb_pseudo_sum(const uint8_t src[4], const uint8_t dst[4], uint8_t proto,
                              size_t len) {
    uint8_t pseudo[12];
    memcpy(pseudo, src, 4);
    memcpy(pseudo + 4, dst, 4);
    pseudo[8] = 0;
    pseudo[9] = proto;
    nb_wr16(pseudo + 10, (uint16_t)len);
    uint32_t sum = nb_sum(pseudo, sizeof(pseudo), 0);
    while (sum >> 16) sum = (sum & 0xFFFFu) + (sum >> 16);
    return (uint16_t)sum;
}

static uint64_t nb_monotonic_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000ULL + (uint64_t)ts.tv_nsec / 1000000ULL;
}

void nb_init(struct nb_dev *dev, const uint8_t mac[6], nb_resolve_fn resolve, void *ctx) {
    memset(dev, 0, sizeof(*dev));
    memcpy(dev->mac, mac, 6);
    dev->resolve = resolve;
    dev->resolve_ctx = ctx;
    dev->guest_ip[0] = 10;
    dev->guest_ip[1] = 0;
    dev->guest_ip[2] = 2;
    dev->guest_ip[3] = 15;
    dev->gateway_ip[0] = 10;
    dev->gateway_ip[1] = 0;
    dev->gateway_ip[2] = 2;
    dev->gateway_ip[3] = 2;
    dev->dns_ip[0] = 10;
    dev->dns_ip[1] = 0;
    dev->dns_ip[2] = 2;
    dev->dns_ip[3] = 3;
    dev->ip_id = 0x100;
    dev->rng = (uint32_t)time(NULL) ^ ((uint32_t)getpid() << 16) ^ 0x9e3779b9u;
    if (!dev->rng) dev->rng = 1;
    dev->now_ms = nb_monotonic_ms();
}

/* ------------------------------------------------------------------ emit */

static int nb_emit_eth_ip(struct nb_dev *dev, struct nb_queue *out, const uint8_t dst_mac[6],
                          const uint8_t src_ip[4], const uint8_t dst_ip[4], uint8_t proto,
                          const uint8_t *payload, size_t plen) {
    if (plen > NB_MAX_FRAME - 14 - 20) return -1;
    uint8_t frame[NB_MAX_FRAME];
    memset(frame, 0, 14 + 20);
    memcpy(frame, dst_mac, 6);
    memcpy(frame + 6, dev->mac, 6);
    frame[12] = 0x08;
    frame[13] = 0x00;
    uint8_t *ip = frame + 14;
    ip[0] = 0x45;
    ip[1] = 0;
    nb_wr16(ip + 2, (uint16_t)(20 + plen));
    nb_wr16(ip + 4, dev->ip_id++);
    nb_wr16(ip + 6, 0);
    ip[8] = 64;
    ip[9] = proto;
    memcpy(ip + 12, src_ip, 4);
    memcpy(ip + 16, dst_ip, 4);
    nb_wr16(ip + 10, nb_sum_finish(nb_sum(ip, 20, 0)));
    memcpy(ip + 20, payload, plen);
    return nb_queue_push(out, frame, 14 + 20 + plen);
}

static int nb_emit_arp_reply(struct nb_dev *dev, struct nb_queue *out, const uint8_t dst_mac[6],
                             const uint8_t sender_ip[4], const uint8_t target_ip[4]) {
    uint8_t frame[42 + 18];
    memset(frame, 0, sizeof(frame));
    memcpy(frame, dst_mac, 6);
    memcpy(frame + 6, dev->mac, 6);
    frame[12] = 0x08;
    frame[13] = 0x06;
    uint8_t *arp = frame + 14;
    nb_wr16(arp + 0, 1);      /* Ethernet */
    nb_wr16(arp + 2, 0x0800); /* IPv4 */
    arp[4] = 6;
    arp[5] = 4;
    nb_wr16(arp + 6, 2); /* reply */
    memcpy(arp + 8, dev->mac, 6);
    memcpy(arp + 14, sender_ip, 4);
    memcpy(arp + 18, dst_mac, 6);
    memcpy(arp + 24, target_ip, 4);
    /* Pad to 60 bytes (minimum Ethernet frame without FCS). */
    return nb_queue_push(out, frame, 60);
}

static int nb_emit_icmp_reply(struct nb_dev *dev, struct nb_queue *out, const uint8_t dst_mac[6],
                              const uint8_t src_ip[4], const uint8_t dst_ip[4],
                              const uint8_t *icmp, size_t icmp_len) {
    if (icmp_len < 8 || icmp_len > NB_MAX_FRAME - 14 - 20) return -1;
    uint8_t reply[NB_MAX_FRAME];
    memcpy(reply, icmp, icmp_len);
    reply[0] = 0; /* echo reply */
    reply[1] = 0;
    reply[2] = 0;
    reply[3] = 0;
    nb_wr16(reply + 2, nb_sum_finish(nb_sum(reply, icmp_len, 0)));
    return nb_emit_eth_ip(dev, out, dst_mac, src_ip, dst_ip, 1, reply, icmp_len);
}

static int nb_emit_udp(struct nb_dev *dev, struct nb_queue *out, const uint8_t dst_mac[6],
                       const uint8_t src_ip[4], uint16_t src_port, uint16_t dst_port,
                       const uint8_t *payload, size_t plen) {
    if (plen > NB_MAX_FRAME - 14 - 20 - 8) return -1;
    uint8_t segment[NB_MAX_FRAME - 14 - 20];
    size_t ulen = 8 + plen;
    nb_wr16(segment + 0, src_port);
    nb_wr16(segment + 2, dst_port);
    nb_wr16(segment + 4, (uint16_t)ulen);
    nb_wr16(segment + 6, 0);
    memcpy(segment + 8, payload, plen);
    uint16_t psum = nb_pseudo_sum(src_ip, dev->guest_ip, 17, ulen);
    uint32_t sum = nb_sum(segment, ulen, psum);
    uint16_t csum = nb_sum_finish(sum);
    if (csum == 0) csum = 0xFFFF;
    nb_wr16(segment + 6, csum);
    return nb_emit_eth_ip(dev, out, dst_mac, src_ip, dev->guest_ip, 17, segment, ulen);
}

static int nb_emit_tcp(struct nb_dev *dev, struct nb_queue *out, const uint8_t dst_mac[6],
                       const uint8_t src_ip[4], uint16_t src_port, uint16_t dst_port,
                       uint32_t seq, uint32_t ack, uint8_t flags, uint16_t window,
                       const uint8_t *payload, size_t plen, int with_mss) {
    if (plen > NB_MSS) return -1;
    uint8_t segment[NB_MSS + 40];
    size_t hlen = with_mss ? 24 : 20;
    size_t tlen = hlen + plen;
    memset(segment, 0, hlen);
    nb_wr16(segment + 0, src_port);
    nb_wr16(segment + 2, dst_port);
    nb_wr32(segment + 4, seq);
    nb_wr32(segment + 8, ack);
    segment[12] = (uint8_t)((hlen / 4) << 4);
    segment[13] = flags;
    nb_wr16(segment + 14, window);
    nb_wr16(segment + 16, 0); /* checksum */
    nb_wr16(segment + 18, 0); /* urgent */
    if (with_mss) {
        segment[20] = 2; /* MSS option */
        segment[21] = 4;
        nb_wr16(segment + 22, NB_MSS);
    }
    if (plen) memcpy(segment + hlen, payload, plen);
    uint16_t psum = nb_pseudo_sum(src_ip, dev->guest_ip, 6, tlen);
    uint32_t sum = nb_sum(segment, tlen, psum);
    nb_wr16(segment + 16, nb_sum_finish(sum));
    return nb_emit_eth_ip(dev, out, dst_mac, src_ip, dev->guest_ip, 6, segment, tlen);
}

/* --------------------------------------------------------------- helpers */

static int32_t nb_seq_diff(uint32_t a, uint32_t b) {
    return (int32_t)(a - b);
}

static int nb_ipv4_equal(const uint8_t a[4], const uint8_t b[4]) {
    return memcmp(a, b, 4) == 0;
}

static int nb_parse_ipv4(const uint8_t *frame, size_t len, const uint8_t **payload,
                         size_t *payload_len, uint8_t *proto, uint8_t src[4], uint8_t dst[4]) {
    if (len < 14 + 20) return -1;
    if (frame[12] != 0x08 || frame[13] != 0x00) return -1;
    const uint8_t *ip = frame + 14;
    if ((ip[0] >> 4) != 4) return -1;
    size_t ihl = (size_t)(ip[0] & 0x0F) * 4;
    if (ihl < 20 || 14 + ihl > len) return -1;
    size_t total = nb_rd16(ip + 2);
    if (total < ihl || 14 + total > len) total = len - 14;
    *proto = ip[9];
    memcpy(src, ip + 12, 4);
    memcpy(dst, ip + 16, 4);
    *payload = ip + ihl;
    *payload_len = total - ihl;
    return 0;
}

static int nb_dns_resolve(nb_resolve_fn resolve, void *ctx, const char *name, uint8_t ip[4]) {
    if (resolve) return resolve(ctx, name, ip);
    struct addrinfo hints;
    memset(&hints, 0, sizeof(hints));
    hints.ai_family = AF_INET;
    hints.ai_socktype = SOCK_STREAM;
    struct addrinfo *result = NULL;
    if (getaddrinfo(name, NULL, &hints, &result) != 0 || !result) return -1;
    struct sockaddr_in *sa = (struct sockaddr_in *)result->ai_addr;
    memcpy(ip, &sa->sin_addr, 4);
    freeaddrinfo(result);
    return 0;
}

static void nb_handle_dns(struct nb_dev *dev, struct nb_queue *out, const uint8_t src_mac[6],
                          const uint8_t *dns, size_t dns_len, uint16_t src_port) {
    (void)src_port;
    if (dns_len < 12) return;
    const uint8_t *question = dns + 12;
    size_t qpos = 12;
    char name[256];
    size_t name_len = 0;
    name[0] = '\0';
    while (qpos < dns_len) {
        uint8_t label = dns[qpos++];
        if (label == 0) break;
        if (label & 0xC0) return; /* compressed question is not expected */
        if (qpos + label > dns_len || name_len + label + 2 >= sizeof(name)) return;
        if (name_len) name[name_len++] = '.';
        for (uint8_t i = 0; i < label; i++) {
            char c = (char)dns[qpos++];
            if (c == '\0') return;
            name[name_len++] = c;
        }
        name[name_len] = '\0';
    }
    if (qpos + 4 > dns_len) return;
    uint16_t qtype = nb_rd16(dns + qpos);
    uint16_t qclass = nb_rd16(dns + qpos + 2);
    size_t qend = qpos + 4;
    if (qclass != 1) return;

    uint8_t response[512];
    memset(response, 0, sizeof(response));
    memcpy(response, dns, 2); /* transaction id */
    uint16_t flags = 0x8180;  /* response, recursion available */
    uint16_t ancount = 0;
    uint8_t resolved[4];
    int ok = (qtype == 1) && (nb_dns_resolve(dev->resolve, dev->resolve_ctx, name, resolved) == 0);
    if (!ok && qtype == 1) flags = 0x8183; /* NXDOMAIN for A */
    response[2] = (uint8_t)(flags >> 8);
    response[3] = (uint8_t)(flags & 0xFF);
    nb_wr16(response + 4, 1);
    nb_wr16(response + 6, ok ? 1 : 0);
    nb_wr16(response + 8, 0);
    nb_wr16(response + 10, 0);
    size_t qlen = qend - 12;
    if (12 + qlen + (ok ? 16 : 0) > sizeof(response)) return;
    memcpy(response + 12, question, qlen);
    size_t pos = 12 + qlen;
    if (ok) {
        response[pos++] = 0xC0;
        response[pos++] = 0x0C;
        response[pos++] = 0;
        response[pos++] = 1; /* A */
        response[pos++] = 0;
        response[pos++] = 1; /* IN */
        nb_wr32(response + pos, 60);
        pos += 4;
        nb_wr16(response + pos, 4);
        pos += 2;
        memcpy(response + pos, resolved, 4);
        pos += 4;
        ancount = 1;
    }
    (void)ancount;
    nb_emit_udp(dev, out, src_mac, dev->dns_ip, 53, src_port, response, pos);
}

/* -------------------------------------------------------------- TCP core */

static struct nb_tcp_flow *tcp_find(struct nb_dev *dev, const uint8_t remote_ip[4],
                                    uint16_t local_port, uint16_t remote_port) {
    for (int i = 0; i < NB_MAX_TCP; i++) {
        struct nb_tcp_flow *flow = &dev->tcp[i];
        if (!flow->used) continue;
        if (flow->local_port == local_port && flow->remote_port == remote_port &&
            nb_ipv4_equal(flow->remote_ip, remote_ip))
            return flow;
    }
    return NULL;
}

static struct nb_tcp_flow *tcp_alloc(struct nb_dev *dev, const uint8_t remote_ip[4],
                                     uint16_t local_port, uint16_t remote_port) {
    for (int i = 0; i < NB_MAX_TCP; i++) {
        if (!dev->tcp[i].used) {
            struct nb_tcp_flow *flow = &dev->tcp[i];
            memset(flow, 0, sizeof(*flow));
            flow->used = 1;
            flow->fd = -1;
            memcpy(flow->remote_ip, remote_ip, 4);
            flow->local_port = local_port;
            flow->remote_port = remote_port;
            flow->last_ms = dev->now_ms;
            return flow;
        }
    }
    return NULL;
}

static void tcp_close(struct nb_tcp_flow *flow) {
    if (flow->fd >= 0) close(flow->fd);
    flow->fd = -1;
    flow->used = 0;
    flow->state = 0;
}

static void tcp_send_synack(struct nb_dev *dev, struct nb_tcp_flow *flow, struct nb_queue *out) {
    uint16_t win = (uint16_t)(sizeof(flow->rxbuf) > 65535 ? 65535 : sizeof(flow->rxbuf));
    nb_emit_tcp(dev, out, dev->guest_mac, flow->remote_ip, flow->remote_port, flow->local_port,
                flow->our_isn, flow->rcv_nxt, 0x12 /* SYN|ACK */, win, NULL, 0, 1);
    flow->snd_nxt = flow->our_isn + 1;
}

static void tcp_send_rst(struct nb_dev *dev, struct nb_tcp_flow *flow, struct nb_queue *out) {
    nb_emit_tcp(dev, out, dev->guest_mac, flow->remote_ip, flow->remote_port, flow->local_port,
                flow->snd_nxt ? flow->snd_nxt : flow->our_isn, flow->rcv_nxt,
                0x14 /* RST|ACK */, 0, NULL, 0, 0);
}

static int tcp_set_nonblocking(int fd) {
    int flags = fcntl(fd, F_GETFL, 0);
    if (flags < 0) return -1;
    return fcntl(fd, F_SETFL, flags | O_NONBLOCK);
}

static void tcp_handle(struct nb_dev *dev, const uint8_t *frame, size_t frame_len,
                       const uint8_t src_mac[6], const uint8_t remote_ip[4],
                       const uint8_t *tcp, size_t tcp_len, struct nb_queue *out) {
    if (tcp_len < 20) return;
    size_t hlen = (size_t)((tcp[12] >> 4) & 0x0F) * 4;
    if (hlen < 20 || hlen > tcp_len) return;
    uint16_t local_port = nb_rd16(tcp + 0);   /* guest source */
    uint16_t remote_port = nb_rd16(tcp + 2);  /* server destination */
    uint32_t seq = nb_rd32(tcp + 4);
    uint32_t ack = nb_rd32(tcp + 8);
    uint8_t flags = tcp[13];
    uint16_t window = nb_rd16(tcp + 14);
    const uint8_t *payload = tcp + hlen;
    size_t plen = tcp_len - hlen;
    (void)frame;
    (void)frame_len;

    struct nb_tcp_flow *flow = tcp_find(dev, remote_ip, local_port, remote_port);
    if (!flow) {
        if ((flags & 0x02) && !(flags & 0x10)) {
            flow = tcp_alloc(dev, remote_ip, local_port, remote_port);
            if (!flow) {
                /* Table full: refuse the connection. */
                uint8_t zero[6];
                memset(zero, 0, sizeof(zero));
                (void)zero;
                return;
            }
            flow->guest_isn = seq;
            flow->rcv_nxt = seq + 1;
            flow->our_isn = nb_rng_next(dev);
            flow->snd_una = flow->our_isn;
            flow->snd_nxt = flow->our_isn;
            flow->peer_window = window ? window : 65535;
            int fd = socket(AF_INET, SOCK_STREAM, 0);
            if (fd < 0 || tcp_set_nonblocking(fd) != 0) {
                if (fd >= 0) close(fd);
                tcp_close(flow);
                return;
            }
            struct sockaddr_in sa;
            memset(&sa, 0, sizeof(sa));
            sa.sin_family = AF_INET;
            sa.sin_port = htons(remote_port);
            memcpy(&sa.sin_addr, remote_ip, 4);
            int rc = connect(fd, (struct sockaddr *)&sa, sizeof(sa));
            flow->fd = fd;
            if (rc == 0) {
                flow->state = 2;
                tcp_send_synack(dev, flow, out);
            } else if (errno == EINPROGRESS) {
                flow->state = 1;
            } else {
                /* RST with the guest's sequence space. */
                nb_emit_tcp(dev, out, src_mac, remote_ip, remote_port, local_port,
                            flow->guest_isn + 1, seq + 1, 0x14, 0, NULL, 0, 0);
                tcp_close(flow);
            }
        }
        return;
    }
    flow->last_ms = dev->now_ms;
    flow->peer_window = window ? window : 1;

    if (flags & 0x04) { /* RST */
        tcp_close(flow);
        return;
    }
    if (flow->state == 1) { /* connecting */
        if ((flags & 0x02) && !(flags & 0x10)) {
            /* Retransmitted SYN: just swallow; poll sends SYN-ACK once connected. */
        }
        return;
    }
    if ((flags & 0x02) && !(flags & 0x10)) {
        /* Retransmitted SYN on an established flow: re-send SYN-ACK. */
        nb_emit_tcp(dev, out, src_mac, remote_ip, remote_port, local_port, flow->our_isn,
                    flow->rcv_nxt, 0x12, 65535, NULL, 0, 1);
        return;
    }
    if (flags & 0x10) {
        if (nb_seq_diff(ack, flow->snd_una) > 0 && nb_seq_diff(ack, flow->snd_nxt) <= 0) {
            flow->snd_una = ack;
        }
    }
    if (plen > 0) {
        if (nb_seq_diff(seq, flow->rcv_nxt) <= 0) {
            size_t skip = (size_t)nb_seq_diff(flow->rcv_nxt, seq);
            if (skip < plen) {
                size_t take = plen - skip;
                if (flow->tx_len + take <= sizeof(flow->txbuf)) {
                    memcpy(flow->txbuf + flow->tx_len, payload + skip, take);
                    flow->tx_len = (uint16_t)(flow->tx_len + take);
                    flow->rcv_nxt += (uint32_t)take;
                } else {
                    /* Buffers full: reset rather than silently drop bytes. */
                    tcp_send_rst(dev, flow, out);
                    tcp_close(flow);
                    return;
                }
            } else {
                /* Fully duplicate segment; just acknowledge. */
            }
        } else {
            /* Out of order: duplicate ACK tells smoltcp to retransmit. */
        }
        nb_emit_tcp(dev, out, src_mac, remote_ip, remote_port, local_port, flow->snd_nxt,
                    flow->rcv_nxt, 0x10, 65535, NULL, 0, 0);
    }
    if (flags & 0x01) { /* FIN */
        if (!flow->guest_fin) {
            if (nb_seq_diff(seq + (uint32_t)plen, flow->rcv_nxt) == 0) flow->rcv_nxt++;
            flow->guest_fin = 1;
            if (flow->fd >= 0) shutdown(flow->fd, SHUT_WR);
            nb_emit_tcp(dev, out, src_mac, remote_ip, remote_port, local_port, flow->snd_nxt,
                        flow->rcv_nxt, 0x10, 65535, NULL, 0, 0);
        }
    }
    if (flow->guest_fin && flow->fin_sent && nb_seq_diff(flow->snd_una, flow->snd_nxt) == 0) {
        tcp_close(flow);
    }
}

static void tcp_flush_and_poll(struct nb_dev *dev, struct nb_queue *out) {
    for (int i = 0; i < NB_MAX_TCP; i++) {
        struct nb_tcp_flow *flow = &dev->tcp[i];
        if (!flow->used) continue;
        if (dev->now_ms - flow->last_ms > 120000) {
            tcp_close(flow);
            continue;
        }
        if (flow->state == 1) {
            fd_set wfds;
            FD_ZERO(&wfds);
            FD_SET(flow->fd, &wfds);
            struct timeval tv = {0, 0};
            int rc = select(flow->fd + 1, NULL, &wfds, NULL, &tv);
            if (rc > 0 && FD_ISSET(flow->fd, &wfds)) {
                int err = 0;
                socklen_t elen = sizeof(err);
                if (getsockopt(flow->fd, SOL_SOCKET, SO_ERROR, &err, &elen) != 0) err = EIO;
                if (err == 0) {
                    flow->state = 2;
                    tcp_send_synack(dev, flow, out);
                } else {
                    /* Connection refused/unreachable: RST to guest. */
                    uint32_t seq = flow->guest_isn + 1;
                    nb_emit_tcp(dev, out, dev->guest_mac, flow->remote_ip, flow->remote_port,
                                flow->local_port, 0, seq, 0x14, 0, NULL, 0, 0);
                    tcp_close(flow);
                    continue;
                }
            } else if (rc < 0 && errno != EINTR) {
                tcp_close(flow);
                continue;
            }
        }
        if (flow->state != 2 && flow->state != 3) continue;
        /* Flush guest bytes to the host socket. */
        while (flow->tx_len > 0) {
            ssize_t n = send(flow->fd, flow->txbuf, flow->tx_len, MSG_NOSIGNAL);
            if (n > 0) {
                if ((size_t)n < flow->tx_len) memmove(flow->txbuf, flow->txbuf + n, flow->tx_len - n);
                flow->tx_len = (uint16_t)(flow->tx_len - n);
            } else if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR)) {
                break;
            } else {
                tcp_send_rst(dev, flow, out);
                tcp_close(flow);
                break;
            }
        }
        if (!flow->used) continue;
        /* Pull host bytes into the receive buffer. */
        if (!flow->host_eof && flow->rx_len < sizeof(flow->rxbuf)) {
            for (;;) {
                size_t space = sizeof(flow->rxbuf) - flow->rx_len;
                ssize_t n = recv(flow->fd, flow->rxbuf + flow->rx_len, space, 0);
                if (n > 0) {
                    flow->rx_len = (uint16_t)(flow->rx_len + n);
                    flow->last_ms = dev->now_ms;
                    if (flow->rx_len >= sizeof(flow->rxbuf)) break;
                } else if (n == 0) {
                    flow->host_eof = 1;
                    break;
                } else if (errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR) {
                    break;
                } else if (errno == ECONNRESET) {
                    /* A proxy/peer reset after delivering its response is a
                       half-close from the application's point of view. */
                    flow->host_eof = 1;
                    break;
                } else {
                    tcp_send_rst(dev, flow, out);
                    tcp_close(flow);
                    break;
                }
            }
        }
        if (!flow->used) continue;
        /* Send buffered host bytes within the guest's advertised window. */
        while (flow->rx_len > 0) {
            int32_t inflight = nb_seq_diff(flow->snd_nxt, flow->snd_una);
            int32_t room = (int32_t)flow->peer_window - inflight;
            if (room <= 0) break;
            size_t chunk = flow->rx_len;
            if (chunk > NB_MSS) chunk = NB_MSS;
            if ((int32_t)chunk > room) chunk = (size_t)room;
            if (nb_emit_tcp(dev, out, dev->guest_mac, flow->remote_ip, flow->remote_port,
                            flow->local_port, flow->snd_nxt, flow->rcv_nxt, 0x18 /* PSH|ACK */,
                            65535, flow->rxbuf, chunk, 0) != 0)
                break;
            flow->snd_nxt += (uint32_t)chunk;
            if (chunk < flow->rx_len) memmove(flow->rxbuf, flow->rxbuf + chunk, flow->rx_len - chunk);
            flow->rx_len = (uint16_t)(flow->rx_len - chunk);
            flow->last_ms = dev->now_ms;
        }
        /* Half-close once host EOF is drained and acknowledged. */
        if (flow->host_eof && flow->rx_len == 0 && flow->tx_len == 0 && !flow->fin_sent &&
            nb_seq_diff(flow->snd_una, flow->snd_nxt) >= 0) {
            nb_emit_tcp(dev, out, dev->guest_mac, flow->remote_ip, flow->remote_port,
                        flow->local_port, flow->snd_nxt, flow->rcv_nxt, 0x11 /* FIN|ACK */, 65535,
                        NULL, 0, 0);
            flow->snd_nxt++;
            flow->fin_sent = 1;
            flow->state = 3;
        }
        if (flow->fin_sent && !flow->fin_acked && flow->snd_una == flow->snd_nxt) {
            flow->fin_acked = 1;
        }
        if (flow->fin_acked && flow->guest_fin) {
            tcp_close(flow);
        }
    }
}

/* -------------------------------------------------------------- UDP relay */

static void udp_handle(struct nb_dev *dev, const uint8_t *udp, size_t len,
                       const uint8_t src_mac[6], const uint8_t src_ip[4],
                       const uint8_t remote_ip[4], struct nb_queue *out) {
    if (len < 8) return;
    uint16_t local_port = nb_rd16(udp);
    uint16_t remote_port = nb_rd16(udp + 2);
    uint16_t ulen = nb_rd16(udp + 4);
    if (ulen < 8 || ulen > len) ulen = (uint16_t)len;
    const uint8_t *payload = udp + 8;
    size_t plen = (size_t)ulen - 8;
    (void)src_ip;

    if (remote_port == 53 && nb_ipv4_equal(remote_ip, dev->dns_ip)) {
        nb_handle_dns(dev, out, src_mac, payload, plen, local_port);
        return;
    }
    /* Ignore DHCP broadcasts; net_server already uses its static lease. */
    if (remote_ip[0] == 255 || nb_ipv4_equal(remote_ip, dev->guest_ip)) return;
    if (remote_port == 67 || remote_port == 68) return;

    struct nb_udp_flow *flow = NULL;
    for (int i = 0; i < NB_MAX_UDP; i++) {
        struct nb_udp_flow *candidate = &dev->udp[i];
        if (candidate->used && candidate->local_port == local_port &&
            candidate->remote_port == remote_port &&
            nb_ipv4_equal(candidate->remote_ip, remote_ip)) {
            flow = candidate;
            break;
        }
    }
    if (!flow) {
        for (int i = 0; i < NB_MAX_UDP; i++) {
            if (!dev->udp[i].used) {
                flow = &dev->udp[i];
                break;
            }
        }
        if (!flow) return;
        memset(flow, 0, sizeof(*flow));
        int fd = socket(AF_INET, SOCK_DGRAM, 0);
        if (fd < 0 || tcp_set_nonblocking(fd) != 0) {
            if (fd >= 0) close(fd);
            return;
        }
        struct sockaddr_in sa;
        memset(&sa, 0, sizeof(sa));
        sa.sin_family = AF_INET;
        sa.sin_port = htons(remote_port);
        memcpy(&sa.sin_addr, remote_ip, 4);
        if (connect(fd, (struct sockaddr *)&sa, sizeof(sa)) != 0) {
            close(fd);
            return;
        }
        flow->used = 1;
        flow->fd = fd;
        memcpy(flow->remote_ip, remote_ip, 4);
        flow->local_port = local_port;
        flow->remote_port = remote_port;
        flow->last_ms = dev->now_ms;
    }
    flow->last_ms = dev->now_ms;
    if (plen) send(flow->fd, payload, plen, 0);
}

static void udp_poll(struct nb_dev *dev, struct nb_queue *out) {
    for (int i = 0; i < NB_MAX_UDP; i++) {
        struct nb_udp_flow *flow = &dev->udp[i];
        if (!flow->used) continue;
        if (dev->now_ms - flow->last_ms > 60000) {
            close(flow->fd);
            flow->used = 0;
            continue;
        }
        for (;;) {
            uint8_t buf[1500];
            ssize_t n = recv(flow->fd, buf, sizeof(buf), 0);
            if (n >= 0) {
                nb_emit_udp(dev, out, dev->guest_mac, flow->remote_ip, flow->remote_port,
                            flow->local_port, buf, (size_t)n);
            } else if (errno == EAGAIN || errno == EWOULDBLOCK) {
                break;
            } else if (errno == EINTR) {
                continue;
            } else {
                close(flow->fd);
                flow->used = 0;
                break;
            }
        }
    }
}

/* ------------------------------------------------------------- input path */

void nb_input(struct nb_dev *dev, const uint8_t *frame, size_t len, struct nb_queue *out) {
    if (len < 14) return;
    /* Learn the guest's current unicast source MAC. After OP_ATTACHED the
       native net_server adopts the virtio device MAC as its interface
       address, so this can change from the startup default. */
    if ((frame[6] & 1) == 0) memcpy(dev->guest_mac, frame + 6, 6);
    uint16_t ethertype = (uint16_t)(((uint16_t)frame[12] << 8) | frame[13]);
    if (ethertype == 0x0806) {
        if (len < 14 + 28) return;
        const uint8_t *arp = frame + 14;
        if (nb_rd16(arp) != 1 || nb_rd16(arp + 2) != 0x0800 || arp[4] != 6 || arp[5] != 4) return;
        if (nb_rd16(arp + 6) != 1) return; /* only requests */
        uint8_t sender_mac[6];
        uint8_t sender_ip[4];
        uint8_t target_ip[4];
        memcpy(sender_mac, arp + 8, 6);
        memcpy(sender_ip, arp + 14, 4);
        memcpy(target_ip, arp + 24, 4);
        (void)sender_ip;
        static const uint8_t zero_ip[4] = {0, 0, 0, 0};
        if (nb_ipv4_equal(target_ip, zero_ip)) return;
        /* The bridge answers for the gateway, DNS server and any off-link
           destination reached through the gateway MAC. */
        nb_emit_arp_reply(dev, out, sender_mac, target_ip, sender_ip);
        return;
    }
    if (ethertype != 0x0800) return;
    const uint8_t *payload;
    size_t plen;
    uint8_t proto;
    uint8_t src_ip[4], dst_ip[4];
    if (nb_parse_ipv4(frame, len, &payload, &plen, &proto, src_ip, dst_ip) != 0) return;
    memcpy(dev->guest_ip, src_ip, 4);
    uint8_t guest_mac[6];
    memcpy(guest_mac, frame + 6, 6);
    memcpy(dev->guest_mac, guest_mac, 6);

    if (proto == 1) { /* ICMP */
        if (plen < 8) return;
        if (payload[0] == 8 && payload[1] == 0) {
            nb_emit_icmp_reply(dev, out, guest_mac, dst_ip, src_ip, payload, plen);
        }
        return;
    }
    if (proto == 6) { /* TCP */
        tcp_handle(dev, frame, len, guest_mac, dst_ip, payload, plen, out);
        return;
    }
    if (proto == 17) { /* UDP */
        udp_handle(dev, payload, plen, guest_mac, src_ip, dst_ip, out);
        return;
    }
}

void nb_poll(struct nb_dev *dev, uint64_t now_ms, struct nb_queue *out) {
    dev->now_ms = now_ms;
    tcp_flush_and_poll(dev, out);
    udp_poll(dev, out);
}

#endif /* SILVERAPK_NET_BRIDGE_H */
