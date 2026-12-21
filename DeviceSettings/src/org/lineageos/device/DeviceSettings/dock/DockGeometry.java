/*
 * SPDX-FileCopyrightText: 2026 The AxionOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.device.DeviceSettings.dock;

/**
 * Maps between the natural (portrait) screen and the rotated one, so the handle can keep its spot on
 * the glass. Rotations are Surface.ROTATION_* (0 to 3); natW and natH are the portrait size.
 * Self-check: java -ea DockGeometry.java
 */
final class DockGeometry {

    private DockGeometry() {
    }

    /** A portrait rectangle as { x, y, width, height } on the rotated screen. */
    static int[] toScreen(int rotation, int natW, int natH, int x, int y, int w, int h) {
        switch (rotation) {
            case 1: return new int[] { y, natW - x - w, h, w };
            case 2: return new int[] { natW - x - w, natH - y - h, w, h };
            case 3: return new int[] { natH - y - h, x, h, w };
            default: return new int[] { x, y, w, h };
        }
    }

    /** A point on the rotated screen as { x, y } in portrait. */
    static float[] toNatural(int rotation, int natW, int natH, float x, float y) {
        switch (rotation) {
            case 1: return new float[] { natW - y, x };
            case 2: return new float[] { natW - x, natH - y };
            case 3: return new float[] { y, natH - x };
            default: return new float[] { x, y };
        }
    }

    public static void main(String[] args) {
        int w = 1080, h = 2400;
        // Right edge handle, 60x220 at y=600: the edge it touches in each rotation.
        assert java.util.Arrays.equals(toScreen(0, w, h, 1020, 600, 60, 220),
                new int[] { 1020, 600, 60, 220 });
        assert java.util.Arrays.equals(toScreen(1, w, h, 1020, 600, 60, 220),
                new int[] { 600, 0, 220, 60 });
        assert java.util.Arrays.equals(toScreen(2, w, h, 1020, 600, 60, 220),
                new int[] { 0, 1580, 60, 220 });
        assert java.util.Arrays.equals(toScreen(3, w, h, 1020, 600, 60, 220),
                new int[] { 1580, 1020, 220, 60 });
        for (int r = 0; r < 4; r++) {   // the middle of the rectangle maps back to the same point
            int[] s = toScreen(r, w, h, 1020, 600, 60, 220);
            float[] n = toNatural(r, w, h, s[0] + s[2] / 2f, s[1] + s[3] / 2f);
            assert n[0] == 1050 && n[1] == 710 : "rotation " + r;
        }
        System.out.println("ok");
    }
}
