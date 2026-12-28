/*
 * SPDX-FileCopyrightText: varakumar02
 * SPDX-License-Identifier: Apache-2.0
 *
 * libwfdmmsrc_proprietary.so opens the AFE proxy without looking up its device
 * number first. Its pcm_open() calls land here (renamed to wfd_open).
 */

#include <stdio.h>
#include <string.h>

struct pcm;
struct pcm_config;
struct pcm* pcm_open(unsigned int card, unsigned int device, unsigned int flags,
                     struct pcm_config* config);

struct pcm* wfd_open(unsigned int card, unsigned int device, unsigned int flags,
                     struct pcm_config* config) {
    char line[256];
    unsigned int c, d;
    FILE* f = fopen("/proc/asound/pcm", "re");

    while (f && fgets(line, sizeof(line), f)) {
        if (strstr(line, ": AFE-PROXY TX msm-stub-tx-") && sscanf(line, "%u-%u", &c, &d) == 2) {
            card = c;
            device = d;
            break;
        }
    }
    if (f) fclose(f);
    return pcm_open(card, device, flags, config);
}
