#ifndef VIDEO_RESPONSE_H
#define VIDEO_RESPONSE_H

#include "conev.h"

void video_response_open(struct poolhd *pool);
void video_response_forget(struct poolhd *pool, struct eval *val);
void video_response_sent(struct poolhd *pool, struct eval *remote, size_t size);
void video_response_received(struct poolhd *pool, struct eval *remote,
        const char *data, size_t size);

#endif
