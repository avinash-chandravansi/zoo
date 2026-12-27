package io.twoyi.fakecam;

import java.util.LinkedHashMap;
import java.util.Map;

/** Camera API1 parameter strings ("key=value;key=value"). */
final class Params {
    static final String PREVIEW_SIZES = "1280x720,640x480";

    private Params() {
    }

    static Map<String, String> defaults(HostLink.CameraDesc desc) {
        String picture = desc.pictureWidth + "x" + desc.pictureHeight;
        Map<String, String> p = new LinkedHashMap<>();
        p.put("preview-size", "640x480");
        p.put("preview-size-values", PREVIEW_SIZES);
        p.put("preferred-preview-size-for-video", "640x480");
        p.put("preview-format", "yuv420sp");
        p.put("preview-format-values", "yuv420sp");
        p.put("preview-frame-rate", "30");
        p.put("preview-frame-rate-values", "30");
        p.put("preview-fps-range", "15000,30000");
        p.put("preview-fps-range-values", "(15000,30000)");
        p.put("picture-size", picture);
        p.put("picture-size-values", picture);
        p.put("picture-format", "jpeg");
        p.put("picture-format-values", "jpeg");
        p.put("jpeg-quality", "90");
        p.put("jpeg-thumbnail-width", "160");
        p.put("jpeg-thumbnail-height", "120");
        p.put("jpeg-thumbnail-size-values", "160x120,0x0");
        p.put("jpeg-thumbnail-quality", "90");
        p.put("rotation", "0");
        p.put("focus-mode", "auto");
        p.put("focus-mode-values", "auto,continuous-picture,continuous-video,infinity");
        p.put("focus-distances", "Infinity,Infinity,Infinity");
        p.put("focal-length", "4.0");
        p.put("horizontal-view-angle", "62.0");
        p.put("vertical-view-angle", "48.0");
        p.put("max-num-focus-areas", "0");
        p.put("max-num-metering-areas", "0");
        p.put("max-num-detected-faces-hw", "0");
        p.put("max-num-detected-faces-sw", "0");
        p.put("whitebalance", "auto");
        p.put("whitebalance-values", "auto");
        p.put("effect", "none");
        p.put("effect-values", "none");
        p.put("antibanding", "auto");
        p.put("antibanding-values", "auto");
        p.put("scene-mode", "auto");
        p.put("scene-mode-values", "auto");
        p.put("exposure-compensation", "0");
        p.put("max-exposure-compensation", "0");
        p.put("min-exposure-compensation", "0");
        p.put("exposure-compensation-step", "0.5");
        p.put("zoom-supported", "false");
        p.put("smooth-zoom-supported", "false");
        p.put("zoom", "0");
        p.put("max-zoom", "0");
        p.put("zoom-ratios", "100");
        p.put("video-frame-format", "yuv420sp");
        p.put("video-snapshot-supported", "false");
        p.put("video-stabilization-supported", "false");
        p.put("auto-exposure-lock-supported", "false");
        p.put("auto-whitebalance-lock-supported", "false");
        p.put("recording-hint", "false");
        return p;
    }

    static String flatten(Map<String, String> params) {
        StringBuilder out = new StringBuilder();
        for (Map.Entry<String, String> entry : params.entrySet()) {
            if (out.length() > 0) {
                out.append(';');
            }
            out.append(entry.getKey()).append('=').append(entry.getValue());
        }
        return out.toString();
    }

    /** Applies "key=value;..." onto {@code params}. */
    static void merge(Map<String, String> params, String flattened) {
        for (String pair : flattened.split(";")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                params.put(pair.substring(0, eq), pair.substring(eq + 1));
            }
        }
    }

    /** @return {width, height} of a "WxH" value, or null if it is not one. */
    static int[] size(String value) {
        if (value == null) {
            return null;
        }
        int x = value.indexOf('x');
        try {
            return new int[]{Integer.parseInt(value.substring(0, x).trim()),
                    Integer.parseInt(value.substring(x + 1).trim())};
        } catch (RuntimeException e) {
            return null;
        }
    }
}
