#ifndef CONEV_H
#define CONEV_H

#include <stdint.h>
#include <stdbool.h>

#include "params.h"

#ifndef __linux__
    #define NOEPOLL
#endif

#ifdef _WIN32
    #include <ws2tcpip.h>
    #define poll(fds, cnt, to) WSAPoll(fds, cnt, to)
    #define close(fd) closesocket(fd)
#else
    #include <netinet/in.h>
    #include <sys/socket.h>
    #include <unistd.h>
    #include <time.h>
    #include <sys/mman.h>
    
    #ifndef NOEPOLL
        #include <sys/epoll.h>
        #ifndef POLLIN
            #define POLLIN EPOLLIN
            #define POLLOUT EPOLLOUT
            #define POLLERR EPOLLERR
            #define POLLHUP EPOLLHUP
        #endif
        #ifndef POLLRDHUP
            #define POLLRDHUP EPOLLRDHUP
        #endif
    #else
        #include <sys/poll.h>
    #endif
#endif

#ifdef __APPLE__
    #define _POLLDEF POLLHUP
#else
    #define _POLLDEF 0
#endif
#ifndef POLLRDHUP
    #define POLLRDHUP 0
#endif
#define POLLTIMEOUT 0

#define MAX_BUFF_INP 8

struct poolhd;
struct eval;
typedef int (*evcb_t)(struct poolhd *, struct eval *, int);

#define FLAG_S4 1
#define FLAG_S5 2
#define FLAG_CONN 4
#define FLAG_HTTP 8

struct buffer {
    size_t size;
    size_t capacity;
    unsigned int offset;
    ssize_t lock;
    struct buffer *next;
    char data[];
};

struct eval {
    int fd;    
    int index;
    unsigned long long mod_iter;
    evcb_t cb;
    
    long tv_ms;
    struct eval *tv_next, *tv_prev;
    
    struct eval *pair;
    struct buffer *buff, *sq_buff;
    int flag;
    union sockaddr_u addr;
    char *host;
    int host_len;
    
    ssize_t recv_count;
    ssize_t round_sent;
    unsigned int round_count;
    
    struct desync_params *dp;
    uint64_t dp_mask;
    int detect;
    bool mark; //
    
    bool restore_ttl;
    bool restore_md5;
    char *restore_fake;
    size_t restore_fake_len;
    const char *restore_orig;
    size_t restore_orig_len;
    unsigned int part_sent;

#ifdef FIXER_YOUTUBE_STATS
    struct youtube_hello *youtube_hello;
    int youtube_sni;
    bool youtube_sni_checked;
    bool youtube_media_peek_waiting;
    uint64_t youtube_media_mismatch_mask;
    bool youtube_eligible;
    bool youtube_dns;
    unsigned int youtube_user_timeout_ms;
    bool youtube_connect_done;
    bool youtube_tcp_connected;
    uint64_t youtube_connected_sample;
    uint64_t youtube_rx_sample;
    bool youtube_api_seen;
    bool youtube_api_ended;
    uint64_t youtube_api_sample;
    uint64_t youtube_api_rx_sample;
    uint64_t video_response_at_ns;
    struct eval *video_response_next, *video_response_prev;
    unsigned int video_response_written;
    bool video_response_tls;
#endif
};

struct poolhd {
    int max;
    int count;
    int efd;
    struct eval **links;
    struct eval *items;
#ifndef NOEPOLL
    struct epoll_event *pevents;
#else
    struct pollfd *pevents;
#endif
    unsigned long long iters;
    bool brk;
    
    struct eval *tv_start, *tv_end;
#ifdef FIXER_YOUTUBE_STATS
    struct eval *video_response_timer;
    struct eval *video_response_head, *video_response_tail;
#endif
    struct buffer *root_buff;
    int buff_count;
};

struct poolhd *init_pool(int count);

struct eval *add_event(struct poolhd *pool, evcb_t cb, int fd, int e);

struct eval *add_pair(struct poolhd *pool, struct eval *val, int sfd, int e);

void del_event(struct poolhd *pool, struct eval *val);

void destroy_pool(struct poolhd *pool);

struct eval *next_event(struct poolhd *pool, int *offs, int *type, int ms);

int mod_etype(struct poolhd *pool, struct eval *val, int type);

void set_timer(struct poolhd *pool, struct eval *val, long ms);

void remove_timer(struct poolhd *pool, struct eval *val);

void loop_event(struct poolhd *pool);

struct buffer *buff_pop(struct poolhd *pool, size_t size);

void buff_push(struct poolhd *pool, struct buffer *buff);

void buff_destroy(struct buffer *root);

static struct buffer *buff_ppop(struct poolhd *pool, size_t size)
{
    struct buffer *b = buff_pop(pool, size);
    if (b) buff_push(pool, b);
    return b;
}
#endif
