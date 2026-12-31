// 占位头：青檬不用 WebP（运行时图标/封面都是 PNG/JPEG），只提供 WebPDecodeBGRA 符号让 image_native.c 能链上
#ifndef QM_WEBP_DECODE_STUB_H
#define QM_WEBP_DECODE_STUB_H
#include <stddef.h>
#include <stdint.h>
unsigned char* WebPDecodeBGRA(const uint8_t* data, size_t data_size, int* width, int* height);
#endif
