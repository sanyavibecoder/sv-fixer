#define _GNU_SOURCE

#include <poll.h>
#include "video-response.h"

#include <errno.h>
#include <linux/tcp.h>
#include <stddef.h>
#include <sys/ioctl.h>
#include <sys/timerfd.h>

#include "error.h"

#define NS_PER_SECOND UINT64_C(1000000000)
#define RESPONSE_WAIT_NS (5 * NS_PER_SECOND)

enum {
    EARLY_RX_LIMIT = 16 * 1024,
    REQUEST_MIN_BYTES = 2 * 1024,
    EXPIRY_BATCH = 32,
};

static uint64_t monotonic_ns(void)
{
    struct timespec time;
    if (clock_gettime(CLOCK_MONOTONIC, &time) != 0)
        return 0;
    return (uint64_t)time.tv_sec * NS_PER_SECOND + time.tv_nsec;
}

static void program_timer(const struct poolhd *pool)
{
    if (!pool->video_response_timer)
        return;
    uint64_t deadline = pool->video_response_head ?
        pool->video_response_head->video_response_at_ns : 0;
    const struct itimerspec schedule = {
        .it_value = {
            .tv_sec = deadline / NS_PER_SECOND,
            .tv_nsec = deadline % NS_PER_SECOND,
        },
    };
    if (timerfd_settime(pool->video_response_timer->fd, TFD_TIMER_ABSTIME, &schedule, NULL) != 0)
        uniperror("set video response timer");
}

static void unlink_deadline(struct poolhd *pool, struct eval *val)
{
    if (val->video_response_prev)
        val->video_response_prev->video_response_next = val->video_response_next;
    else
        pool->video_response_head = val->video_response_next;
    if (val->video_response_next)
        val->video_response_next->video_response_prev = val->video_response_prev;
    else
        pool->video_response_tail = val->video_response_prev;

    val->video_response_at_ns = 0;
    val->video_response_prev = NULL;
    val->video_response_next = NULL;
}

void video_response_forget(struct poolhd *pool, struct eval *val)
{
    if (val == pool->video_response_timer)
        pool->video_response_timer = NULL;
    if (!val->video_response_at_ns)
        return;
    bool was_head = val == pool->video_response_head;
    unlink_deadline(pool, val);
    if (was_head)
        program_timer(pool);
}

void video_response_received(struct poolhd *pool, struct eval *remote,
        const char *data, size_t size)
{
    // The receive count still describes bytes read before this chunk.
    ssize_t previous = remote->recv_count;
    if (previous == 0)
        remote->video_response_tls = (unsigned char)data[0] == 22;
    if (remote->video_response_tls && previous < 2) {
        size_t version_offset = previous == 0 ? 1 : 0;
        if (size > version_offset && (unsigned char)data[version_offset] != 3)
            remote->video_response_tls = false;
    }

    if (remote->video_response_written) {
        video_response_forget(pool, remote);
        remote->video_response_written = 0;
    }
}

void video_response_sent(struct poolhd *pool, struct eval *remote, size_t size)
{
    if (remote->video_response_written >= REQUEST_MIN_BYTES || !pool->video_response_timer ||
            params.timeout || !remote->youtube_eligible || remote->pair->youtube_sni <= 0 ||
            !remote->video_response_tls || !remote->recv_count || remote->recv_count >= EARLY_RX_LIMIT)
        return;

    unsigned int remaining = REQUEST_MIN_BYTES - remote->video_response_written;
    if (size < remaining) {
        remote->video_response_written += size;
        return;
    }
    remote->video_response_written = REQUEST_MIN_BYTES;
    uint64_t now = monotonic_ns();
    if (!now)
        return;

    // All deadlines have the same delay, so append in expiry order.
    remote->video_response_at_ns = now + RESPONSE_WAIT_NS;
    remote->video_response_prev = pool->video_response_tail;
    if (pool->video_response_tail)
        pool->video_response_tail->video_response_next = remote;
    else
        pool->video_response_head = remote;
    pool->video_response_tail = remote;
    if (!remote->video_response_prev)
        program_timer(pool);
}

static bool server_silent(const struct eval *remote)
{
    const struct eval *client = remote->pair;
    int client_output;
    if (!client || remote->buff || client->buff ||
            ioctl(client->fd, TIOCOUTQ, &client_output) != 0 || client_output != 0)
        return false;

    struct tcp_info info;
    socklen_t len = sizeof(info);
    if (getsockopt(remote->fd, IPPROTO_TCP, TCP_INFO, &info, &len) != 0 ||
            len < offsetof(struct tcp_info, tcpi_notsent_bytes) + sizeof(info.tcpi_notsent_bytes) ||
            info.tcpi_unacked || info.tcpi_notsent_bytes)
        return false;

    // Let the relay handle data, EOF and pending socket errors without
    // consuming any of those notifications here.
    struct pollfd readable = { .fd = remote->fd, .events = POLLIN | POLLRDHUP };
    return poll(&readable, 1, 0) == 0 && !readable.revents;
}

static int on_video_response_timer(struct poolhd *pool, struct eval *timer, int events)
{
    (void)events;
    uint64_t expirations;
    ssize_t count = read(timer->fd, &expirations, sizeof(expirations));
    if (count < 0 && (errno == EAGAIN || errno == EINTR))
        return 0;
    if (count != (ssize_t)sizeof(expirations))
        return -1;

    uint64_t now = monotonic_ns();
    for (unsigned int i = 0; i < EXPIRY_BATCH; i++) {
        struct eval *remote = pool->video_response_head;
        if (!remote || remote->video_response_at_ns > now)
            break;
        unlink_deadline(pool, remote);

        // A veto leaves this response epoch disarmed. A later response starts
        // a new epoch, and TCP_USER_TIMEOUT still handles pending upstream data.
        if (!server_silent(remote))
            continue;

        struct linger reset = { .l_onoff = 1 };
        if (setsockopt(remote->pair->fd, SOL_SOCKET, SO_LINGER, &reset, sizeof(reset)) != 0)
            uniperror("set video response reset");
        del_event(pool, remote);
    }
    program_timer(pool);
    return 0;
}

void video_response_open(struct poolhd *pool)
{
    if (params.timeout)
        return;
    int fd = timerfd_create(CLOCK_MONOTONIC, TFD_CLOEXEC | TFD_NONBLOCK);
    if (fd < 0)
        return;
    pool->video_response_timer = add_event(pool, on_video_response_timer, fd, POLLIN);
    if (!pool->video_response_timer)
        close(fd);
}
