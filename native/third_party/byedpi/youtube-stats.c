#include "youtube-stats.h"

#include <errno.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <sys/un.h>

#include "packets.h"

#define HISTORY_SECONDS 60
#define DNS_ADDRESSES 256
#define DNS_ANSWER_LIMIT 32
#define CLIENT_HELLO_LIMIT 16384
#define YOUTUBE_SNI_API -2

struct youtube_hello {
    uint8_t header[5];
    unsigned int header_used;
    unsigned int record_left;
    unsigned int length;
    unsigned int expected;
    char data[5 + CLIENT_HELLO_LIMIT];
};

// Event-loop-owned. DNS hints contain binary addresses and expire in the proxy process.
static struct {
    uint8_t address[16];
    uint64_t expires;
} hints[DNS_ADDRESSES];
static unsigned int hint_cursor;
static int stats_fd = -1;
static char socket_path[sizeof(((struct sockaddr_un *)0)->sun_path)];

static struct {
    uint64_t id;
    uint64_t started;
    uint64_t ok_dns, ok_sni, failed_dns, failed_sni, existing;
    uint64_t total;
    uint64_t last_recv;
    struct {
        uint64_t second;
        uint64_t bytes;
    } rates[HISTORY_SECONDS];
} sample;

static struct {
    uint64_t id;
    uint64_t started;
    uint64_t connections, existing, connected, received;
    uint64_t server_hello, tls_alert, no_response, bytes;
} feed;

static uint64_t now_ms(void)
{
    struct timespec ts;
    clock_gettime(CLOCK_BOOTTIME, &ts);
    return (uint64_t)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

static void set_hint(const uint8_t *address, uint64_t now, uint32_t ttl)
{
    unsigned int pos = DNS_ADDRESSES;
    for (unsigned int i = 0; i < DNS_ADDRESSES; i++) {
        if (!memcmp(hints[i].address, address, 16)) {
            pos = i;
            break;
        }
        if (pos == DNS_ADDRESSES && hints[i].expires <= now)
            pos = i;
    }
    if (pos == DNS_ADDRESSES)
        pos = hint_cursor++ % DNS_ADDRESSES;
    memcpy(hints[pos].address, address, 16);
    hints[pos].expires = now + ttl;
}

static void finish_sample(const struct sockaddr_un *peer, socklen_t len, uint64_t now)
{
    uint64_t duration = now - sample.started;
    if (sample.total && duration <= sample.last_recv)
        duration = sample.last_recv + 1;
    uint64_t seconds = (duration + 999) / 1000;
    uint64_t start = seconds > HISTORY_SECONDS ? seconds - HISTORY_SECONDS : 0;
    unsigned int count = 0;
    uint64_t response[10 + HISTORY_SECONDS] = {
        sample.id, duration, sample.ok_dns, sample.ok_sni, sample.failed_dns,
        sample.failed_sni, sample.existing, sample.total, start,
        sample.total ? sample.last_recv + 1 : 0
    };
    for (uint64_t second = start; second < seconds; second++) {
        unsigned int i = second % HISTORY_SECONDS;
        uint64_t bytes = sample.rates[i].second == second ? sample.rates[i].bytes : 0;
        uint64_t length = duration - second * 1000;
        response[10 + count++] = length >= 1000 ? bytes : bytes * 1000 / length;
    }
    sendto(stats_fd, response, (10 + count) * sizeof(uint64_t), MSG_DONTWAIT,
        (const struct sockaddr *)peer, len);
    sample.id = 0;
}

static void finish_feed(const struct sockaddr_un *peer, socklen_t len, uint64_t now)
{
    uint64_t response[] = {
        feed.id, now - feed.started, feed.connections, feed.existing, feed.connected,
        feed.received, feed.server_hello, feed.tls_alert, feed.no_response, feed.bytes
    };
    sendto(stats_fd, response, sizeof(response), MSG_DONTWAIT, (const struct sockaddr *)peer, len);
    feed.id = 0;
}

static int stats_event(struct poolhd *pool, struct eval *val, int events)
{
    (void)pool;
    (void)val;
    (void)events;
    // Bound the amount of control work ahead of pending proxy events.
    for (int i = 0; i < 16; i++) {
        uint8_t msg[5 + 16 * DNS_ANSWER_LIMIT];
        struct sockaddr_un peer;
        socklen_t len = sizeof(peer);
        ssize_t size = recvfrom(stats_fd, msg, sizeof(msg), MSG_DONTWAIT, (struct sockaddr *)&peer, &len);
        if (size <= 0)
            break;
        uint64_t now = now_ms();
        if (msg[0] == 'D' && size >= 21 && (size - 5) % 16 == 0) {
            uint32_t ttl;
            memcpy(&ttl, msg + 1, sizeof(ttl));
            if (ttl > 600000)
                continue;
            for (int j = 5; j < size; j += 16)
                set_hint(msg + j, now, ttl);
        }
        else if (size == 9) {
            uint64_t id;
            memcpy(&id, msg + 1, sizeof(id));
            if (msg[0] == 'B' && id) {
                memset(&sample, 0, sizeof(sample));
                sample.id = id;
                sample.started = now;
            }
            else if (msg[0] == 'E' && id && id == sample.id) {
                finish_sample(&peer, len, now);
            }
            else if (msg[0] == 'C' && id == sample.id) {
                sample.id = 0;
            }
            else if (msg[0] == 'F' && id) {
                memset(&feed, 0, sizeof(feed));
                feed.id = id;
                feed.started = now;
            }
            else if (msg[0] == 'G' && id && id == feed.id) {
                finish_feed(&peer, len, now);
            }
            else if (msg[0] == 'X' && id == feed.id) {
                feed.id = 0;
            }
        }
    }
    return 0;
}

void youtube_stats_open(struct poolhd *pool)
{
    const char *path = getenv("FIXER_PLAYBACK_SOCKET");
    if (!path || !*path || strlen(path) >= sizeof(socket_path))
        return;
    struct sockaddr_un local = { .sun_family = AF_UNIX };
    strcpy(local.sun_path, path);
    int fd = socket(AF_UNIX, SOCK_DGRAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
    if (fd < 0)
        return;
    if (bind(fd, (const struct sockaddr *)&local, sizeof(local)) < 0) {
        close(fd);
        return;
    }
    if (!add_event(pool, stats_event, fd, POLLIN)) {
        close(fd);
        unlink(path);
        return;
    }
    strcpy(socket_path, path);
    stats_fd = fd;
}

void youtube_stats_close(void)
{
    // The event pool closes the descriptor.
    if (stats_fd >= 0)
        unlink(socket_path);
    stats_fd = -1;
}

bool youtube_stats_eligible(const union sockaddr_u *addr, const struct eval *client)
{
    // Only the real TLS destination. Custom route targets can be loopback relays.
    if (stats_fd < 0 || client->dp->custom_dst || addr->in.sin_port != htons(443))
        return false;
    if (addr->sa.sa_family == AF_INET) {
        uint32_t ipv4 = ntohl(addr->in.sin_addr.s_addr);
        return ipv4 && (ipv4 >> 24) != 127;
    }
    if (addr->sa.sa_family != AF_INET6)
        return false;
    const struct in6_addr *ipv6 = &addr->in6.sin6_addr;
    if (IN6_IS_ADDR_V4MAPPED(ipv6))
        return ipv6->s6_addr[12] != 127 && !!(ipv6->s6_addr[12] | ipv6->s6_addr[13] |
            ipv6->s6_addr[14] | ipv6->s6_addr[15]);
    return !IN6_IS_ADDR_LOOPBACK(ipv6) && !IN6_IS_ADDR_UNSPECIFIED(ipv6);
}

bool youtube_stats_dns(const union sockaddr_u *addr)
{
    // The app sends its hint before returning DNS to TUN. Consume queued hints even
    // if epoll happened to deliver the new SOCKS connection before the control socket.
    int saved_error = errno;
    stats_event(NULL, NULL, 0);
    errno = saved_error;
    uint8_t ipv4[16] = { [10] = 0xff, [11] = 0xff };
    const void *address = &addr->in6.sin6_addr;
    if (addr->sa.sa_family == AF_INET) {
        memcpy(ipv4 + 12, &addr->in.sin_addr, 4);
        address = ipv4;
    }
    uint64_t now = now_ms();
    for (unsigned int i = 0; i < DNS_ADDRESSES; i++) {
        if (hints[i].expires > now && !memcmp(hints[i].address, address, 16))
            return true;
    }
    return false;
}

void youtube_stats_immediate_failure(const struct eval *client, bool dns)
{
    if (feed.id && client->youtube_sni == YOUTUBE_SNI_API) {
        // An immediate connect failure is attributable only on a retry with known SNI.
        feed.connections++;
        feed.no_response++;
    }
    if (!sample.id)
        return;
    if (client->youtube_sni > 0)
        sample.failed_sni++;
    else if (!client->youtube_sni && dns)
        sample.failed_dns++;
}

static bool feed_activity(struct eval *remote)
{
    if (!remote->youtube_eligible || remote->pair->youtube_sni != YOUTUBE_SNI_API)
        return false;
    if (feed.id && remote->youtube_api_sample != feed.id) {
        remote->youtube_api_sample = feed.id;
        feed.connections++;
        feed.existing += remote->youtube_api_seen;
        feed.connected += remote->youtube_tcp_connected;
    }
    remote->youtube_api_seen = true;
    return feed.id != 0;
}

void youtube_stats_upstream_end(struct eval *remote)
{
    if (remote->youtube_api_ended || remote->recv_count || !feed_activity(remote))
        return;
    remote->youtube_api_ended = true;
    feed.no_response++;
}

void youtube_stats_upstream_write_error(struct eval *remote, int error)
{
    if (remote->flag == FLAG_CONN && (error == EPIPE || error == ENOTCONN || error == ECONNRESET ||
            error == ECONNREFUSED || error == ETIMEDOUT || error == EHOSTUNREACH || error == ENETUNREACH))
        youtube_stats_upstream_end(remote);
}

void youtube_stats_connect_error(struct eval *remote, int error)
{
    if (!remote->youtube_eligible || !error)
        return;
    youtube_stats_upstream_end(remote);
    if (remote->youtube_connect_done)
        return;
    // The installed socket can contribute at most one terminal API event.
    if (remote->pair->youtube_sni != YOUTUBE_SNI_API)
        youtube_stats_immediate_failure(remote->pair, remote->youtube_dns);
    remote->youtube_connect_done = true;
}

void youtube_stats_connect_closing(struct eval *remote)
{
    if (!remote->youtube_eligible || remote->youtube_connect_done)
        return;
    // The caller has already decided to close both sockets. Only read SO_ERROR
    // here, where nobody will need the pending error for routing or retries.
    int saved_error = errno;
    int error = 0;
    socklen_t len = sizeof(error);
    if (getsockopt(remote->fd, SOL_SOCKET, SO_ERROR, &error, &len) == 0)
        youtube_stats_connect_error(remote, error);
    errno = saved_error;
}

static void connected(struct eval *remote)
{
    if (remote->youtube_connect_done)
        return;
    remote->youtube_connect_done = true;
    remote->youtube_tcp_connected = true;
    if (feed.id && remote->youtube_api_sample == feed.id)
        feed.connected++;
    remote->youtube_connected_sample = sample.id;
    if (!sample.id)
        return;
    if (remote->pair->youtube_sni > 0)
        sample.ok_sni++;
    else if (!remote->pair->youtube_sni && remote->youtube_dns)
        sample.ok_dns++;
}

void youtube_stats_check_connected(struct eval *remote)
{
    if (!remote->youtube_eligible || remote->youtube_connect_done)
        return;
    // A writability notification alone doesn't prove the socket reached its peer.
    // Unlike SO_ERROR, getpeername does not consume an error the proxy still needs.
    union sockaddr_u address;
    socklen_t len = sizeof(address);
    int saved_error = errno;
    if (getpeername(remote->fd, &address.sa, &len) == 0)
        connected(remote);
    errno = saved_error;
}

// Reassemble the first TLS message across recv calls and handshake records.
// Returns the complete reconstructed length including the first record header,
// zero for partial or -1 for invalid. A first plaintext alert is possible from the server.
static int append_hello(struct youtube_hello *hello, const char *data, size_t size, bool server)
{
    while (size) {
        if (!hello->record_left) {
            unsigned int needed = sizeof(hello->header) - hello->header_used;
            unsigned int used = size < needed ? size : needed;
            memcpy(hello->header + hello->header_used, data, used);
            hello->header_used += used;
            data += used;
            size -= used;
            if (hello->header_used < sizeof(hello->header))
                return 0;
            hello->record_left = (unsigned int)hello->header[3] * 256 + hello->header[4];
            bool alert = server && !hello->length && hello->header[0] == 21 && hello->record_left == 2;
            if ((!alert && hello->header[0] != 22) || hello->header[1] != 3 ||
                    (server && hello->header[2] > 3) ||
                    !hello->record_left || hello->record_left > 16384)
                return -1;
            if (!hello->length)
                memcpy(hello->data, hello->header, sizeof(hello->header));
            if (alert)
                hello->expected = 2;
            hello->header_used = 0;
        }
        unsigned int needed = (hello->expected ? hello->expected : 4) - hello->length;
        unsigned int used = needed < hello->record_left ? needed : hello->record_left;
        if (size < used)
            used = size;
        uint8_t *payload = (uint8_t *)hello->data + sizeof(hello->header);
        memcpy(payload + hello->length, data, used);
        hello->length += used;
        hello->record_left -= used;
        data += used;
        size -= used;
        if (!hello->expected && hello->length == 4) {
            hello->expected = 4 + ((unsigned int)payload[1] << 16) +
                ((unsigned int)payload[2] << 8) + payload[3];
            if (payload[0] != (server ? 2 : 1) ||
                    hello->expected < (server ? 42 : 39) || hello->expected > CLIENT_HELLO_LIMIT)
                return -1;
        }
        if (hello->expected && hello->length == hello->expected)
            return sizeof(hello->header) + hello->length;
    }
    return 0;
}

bool youtube_video_hostname(const char *host, int length)
{
    const char suffix[] = "googlevideo.com";
    const int suffix_length = sizeof(suffix) - 1;
    int offset = length - suffix_length;
    return offset >= 0 && !strncasecmp(host + offset, suffix, suffix_length) &&
        (offset == 0 || host[offset - 1] == '.');
}

static bool youtube_api_hostname(const char *host, int length)
{
    // Keep the exact domain families in sync with YoutubeTunnelStats.Target.API.
    const char *domains[] = { "youtubei.googleapis.com", "youtube.googleapis.com", "youtubei.youtube.com" };
    for (unsigned int i = 0; i < sizeof(domains) / sizeof(domains[0]); i++) {
        int suffix = strlen(domains[i]);
        int offset = length - suffix;
        if (offset >= 0 && (offset == 0 || host[offset - 1] == '.') &&
                !strncasecmp(host + offset, domains[i], suffix))
            return true;
    }
    return false;
}

static void classify_sni(struct eval *client, const char *host, int length)
{
    struct eval *remote = client->pair;
    bool video = youtube_video_hostname(host, length);
    client->youtube_sni = video ? 1 : youtube_api_hostname(host, length) ? YOUTUBE_SNI_API : -1;
    if (sample.id && remote->youtube_connected_sample == sample.id) {
        if (remote->youtube_dns)
            sample.ok_dns--;
        if (video)
            sample.ok_sni++;
    }
}

static void observe_sni(struct eval *client, const char *data, ssize_t size)
{
    if (client->youtube_sni_checked || !client->pair->youtube_eligible)
        return;
    if (!client->youtube_hello) {
        if (!client->recv_count && (uint8_t)data[0] == 22)
            client->youtube_hello = calloc(1, sizeof(*client->youtube_hello));
        if (!client->youtube_hello) {
            client->youtube_sni_checked = true;
            return;
        }
    }
    struct youtube_hello *hello = client->youtube_hello;
    int size_ready = append_hello(hello, data, size, false);
    if (!size_ready)
        return;
    char *host = NULL;
    int length = size_ready > 0 ? parse_tls(hello->data, size_ready, &host) : 0;
    if (length)
        classify_sni(client, host, length);
    free(hello);
    client->youtube_hello = NULL;
    client->youtube_sni_checked = true;
}

static bool valid_server_hello(const struct youtube_hello *hello)
{
    const uint8_t *body = (const uint8_t *)hello->data + 9;
    unsigned int size = hello->length - 4;
    unsigned int end = 38 + body[34]; // Legacy version, random, session ID, cipher, compression.
    if (body[0] != 3 || body[1] > 3 || body[34] > 32 || end > size)
        return false;
    if (end == size)
        return true;
    if (end + 2 > size || (unsigned int)body[end] * 256 + body[end + 1] != size - end - 2)
        return false;
    for (end += 2; end + 4 <= size;) {
        end += 4 + (unsigned int)body[end + 2] * 256 + body[end + 3];
    }
    return end == size;
}

static void observe_api_response(struct eval *remote, const char *data, ssize_t size)
{
    if (!feed_activity(remote))
        return;
    if (remote->youtube_api_rx_sample != feed.id) {
        remote->youtube_api_rx_sample = feed.id;
        feed.received++;
    }
    feed.bytes += size;
    if (!remote->youtube_hello && !remote->recv_count && ((uint8_t)data[0] == 22 || (uint8_t)data[0] == 21))
        remote->youtube_hello = calloc(1, sizeof(*remote->youtube_hello));
    struct youtube_hello *hello = remote->youtube_hello;
    if (!hello)
        return;
    int size_ready = append_hello(hello, data, size, true);
    if (!size_ready)
        return;
    if (size_ready > 0) {
        if (hello->data[0] == 22 && valid_server_hello(hello))
            feed.server_hello++;
        else if (hello->data[0] == 21 && (hello->data[5] == 1 || hello->data[5] == 2))
            feed.tls_alert++;
    }
    free(hello);
    remote->youtube_hello = NULL;
}

void youtube_stats_sent(struct eval *remote)
{
    feed_activity(remote);
}

void youtube_stats_recv(struct eval *val, const char *data, ssize_t size)
{
    if (val->flag != FLAG_CONN) {
        observe_sni(val, data, size);
        feed_activity(val->pair);
        return;
    }
    if (!val->youtube_eligible)
        return;
    // A successful recv is also proof of an established remote TCP connection.
    connected(val);
    observe_api_response(val, data, size);
    if (!sample.id || !youtube_stats_is_video(val))
        return;
    if (val->youtube_connected_sample != sample.id && val->youtube_rx_sample != sample.id) {
        sample.existing++;
        val->youtube_rx_sample = sample.id;
    }
    sample.last_recv = now_ms() - sample.started;
    uint64_t second = sample.last_recv / 1000;
    unsigned int index = second % HISTORY_SECONDS;
    if (sample.rates[index].second != second) {
        sample.rates[index].second = second;
        sample.rates[index].bytes = 0;
    }
    sample.rates[index].bytes += size;
    sample.total += size;
}
