/* RNNoise 0.2's vec_neon.h includes this Opus header but doesn't ship it. */
#ifndef OS_SUPPORT_H
#define OS_SUPPORT_H
#include "common.h"
#define OPUS_CLEAR(dst, n) RNN_CLEAR(dst, n)
#endif
