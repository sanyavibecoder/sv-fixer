#ifndef YOUTUBE_STATS_H
#define YOUTUBE_STATS_H

#include "conev.h"

#ifdef FIXER_YOUTUBE_STATS
void youtube_stats_open(struct poolhd *pool);
void youtube_stats_close(void);
bool youtube_stats_eligible(const union sockaddr_u *addr, const struct eval *client);
bool youtube_stats_dns(const union sockaddr_u *addr);
bool youtube_video_hostname(const char *host, int length);
static inline bool youtube_stats_is_video(const struct eval *remote)
{
    return remote->flag == FLAG_CONN && remote->youtube_eligible && remote->pair &&
        (remote->pair->youtube_sni > 0 ||
        (remote->pair->youtube_sni == 0 && remote->youtube_dns));
}
void youtube_stats_immediate_failure(const struct eval *client, bool dns);
void youtube_stats_connect_error(struct eval *remote, int error);
void youtube_stats_connect_closing(struct eval *remote);
void youtube_stats_check_connected(struct eval *remote);
void youtube_stats_upstream_end(struct eval *remote);
void youtube_stats_upstream_write_error(struct eval *remote, int error);
void youtube_stats_sent(struct eval *remote);
void youtube_stats_recv(struct eval *val, const char *data, ssize_t size);
#endif

#endif
