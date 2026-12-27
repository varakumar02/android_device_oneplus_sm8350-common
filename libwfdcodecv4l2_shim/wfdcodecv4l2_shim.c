/*
 * SPDX-FileCopyrightText: varakumar02
 * SPDX-License-Identifier: Apache-2.0
 *
 * libwfdcodecv4l2_proprietary.so is written for the newer msm video driver.
 * Its ioctl() calls land here (renamed to wfdio) and are translated to the
 * interface of the lahaina msm_vidc driver.
 */

#include <linux/videodev2.h>
#include <stddef.h>
#include <sys/ioctl.h>

/* New driver: id/fourcc/flag sent by the blob. Old: what lahaina expects. */
#define FMT_NEW_NV12_UBWC v4l2_fourcc('Q', '1', '2', 'C')
#define FMT_OLD_NV12_UBWC v4l2_fourcc('Q', '1', '2', '8')
#define OLD_BUF_FLAG_EOS 0x10000000
#define OLD_CID_SECURE 0x992010
#define OLD_CID_FRAME_RATE 0x992077 /* Q16 */

/* msm_vidc_plane_reserved_field_types */
#define PLANE_FD 0
#define PLANE_DATA_OFFSET 1

static const struct {
    __u32 from, to;
    int invert;
} kCtrls[] = {
        {0x992001, OLD_CID_SECURE, 0},
        {0x992003, 0x992038, 0}, /* low latency */
        {0x992043, 0x992013, 0}, /* VUI timing info */
        {0x9909e7, 0x99200e, 0}, /* AU delimiter */
        {0x99200d, 0x99207b, 1}, /* timestamp based RC: enable -> disable */
        {0x99202a, 0x992034, 1}, /* priority: 0 is realtime -> 1 is realtime */
};

/* H.264 has no QP range of its own, the HEVC one takes I, P and B packed. */
static __s32 pack_qp(__s32 qp) {
    return (qp & 0xff) * 0x010101;
}

static int set_ctrl(int fd, __u32 id, __s32 value) {
    struct v4l2_control c = {.id = id, .value = value};
    return ioctl(fd, VIDIOC_S_CTRL, &c);
}

static __u32 to_old_fmt(__u32 fmt) {
    return fmt == FMT_NEW_NV12_UBWC ? FMT_OLD_NV12_UBWC : fmt;
}

int wfdio(int fd, unsigned int req, void* arg) {
    switch (req) {
        case VIDIOC_QUERYCAP: {
            int ret = ioctl(fd, req, arg);
            /*
             * The blob has no extradata buffers. Any write to the secure
             * control drops the extradata plane from the encoder input.
             */
            if (!ret && !(ret = set_ctrl(fd, OLD_CID_SECURE, 1)))
                ret = set_ctrl(fd, OLD_CID_SECURE, 0);
            return ret;
        }
        case VIDIOC_S_FMT: {
            struct v4l2_format* f = arg;
            f->fmt.pix_mp.pixelformat = to_old_fmt(f->fmt.pix_mp.pixelformat);
            break;
        }
        case VIDIOC_ENUM_FRAMESIZES: {
            struct v4l2_frmsizeenum* f = arg;
            f->pixel_format = to_old_fmt(f->pixel_format);
            break;
        }
        case VIDIOC_S_SELECTION:
            /* Not implemented by the driver; the blob only sets the full frame. */
            return 0;
        case VIDIOC_S_PARM: {
            struct v4l2_fract* t = &((struct v4l2_streamparm*)arg)->parm.capture.timeperframe;
            if (!t->numerator) break;
            return set_ctrl(fd, OLD_CID_FRAME_RATE,
                            (__s32)(((__u64)t->denominator << 16) / t->numerator));
        }
        case VIDIOC_S_CTRL: {
            struct v4l2_control* c = arg;
            if (c->id == V4L2_CID_MPEG_VIDEO_H264_MIN_QP)
                return set_ctrl(fd, V4L2_CID_MPEG_VIDEO_HEVC_MIN_QP, pack_qp(c->value));
            if (c->id == V4L2_CID_MPEG_VIDEO_H264_MAX_QP)
                return set_ctrl(fd, V4L2_CID_MPEG_VIDEO_HEVC_MAX_QP, pack_qp(c->value));
            for (size_t i = 0; i < sizeof(kCtrls) / sizeof(kCtrls[0]); i++)
                if (c->id == kCtrls[i].from)
                    return set_ctrl(fd, kCtrls[i].to, kCtrls[i].invert ? !c->value : c->value);
            break;
        }
        case VIDIOC_REQBUFS:
            ((struct v4l2_requestbuffers*)arg)->memory = V4L2_MEMORY_USERPTR;
            break;
        case VIDIOC_QBUF: {
            struct v4l2_buffer* b = arg;
            b->memory = V4L2_MEMORY_USERPTR;
            for (__u32 i = 0; i < b->length; i++) {
                struct v4l2_plane* p = &b->m.planes[i];
                p->reserved[PLANE_FD] = p->m.fd;
                p->reserved[PLANE_DATA_OFFSET] = p->data_offset;
            }
            break;
        }
        case VIDIOC_DQBUF: {
            struct v4l2_buffer* b = arg;
            b->memory = V4L2_MEMORY_USERPTR;
            int ret = ioctl(fd, req, arg);
            if (!ret && (b->flags & OLD_BUF_FLAG_EOS)) b->flags |= V4L2_BUF_FLAG_LAST;
            return ret;
        }
    }
    return ioctl(fd, req, arg);
}
