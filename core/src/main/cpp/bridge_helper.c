#include "bridge_helper.h"

#include <string.h>

/*
 * Pack one traffic counter into 32 bits for the display-only
 * packed Long (upload in the high half, download in the low).
 *
 * 1.7.26 (audit #174): the old 2-bit-type + 30-bit scaled format
 * decoded BACKWARDS when a cumulative counter crossed
 * 1042 MiB (about -8.1 MB), and anything differencing the decoded
 * values read that as a counter reset and re-booked ~1.08 GB.
 * Cumulative accounting now uses the raw int64 counters
 * (nativeQueryTrafficTotalRaw); this packed form is display only.
 *
 * The bits are now the IEEE-754 float32 of the byte count.
 * Float rounding is monotonic, so the decoded value never goes
 * backwards as the counter grows, and the step is fine (128 B at
 * 1 GiB, 1 KiB at 10 GiB) instead of the old ~10.7 MB.
 */
uint64_t down_scale_traffic(uint64_t value) {
    float scaled = (float) value;
    uint32_t bits = 0;

    memcpy(&bits, &scaled, sizeof(bits));

    return bits;
}
