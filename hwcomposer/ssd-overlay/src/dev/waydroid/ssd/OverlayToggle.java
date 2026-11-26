package dev.waydroid.ssd;

/** Toggles the WaydroidSSD caption overlay at runtime as the composer's system UID. */
public final class OverlayToggle {
    private static final String OVERLAY_PACKAGE = "dev.waydroid.nvidia.ssd";
    private static final String SYSTEMUI_OVERLAY_PACKAGE = "dev.waydroid.nvidia.ssd.systemui";

    public static void main(String[] args) {
        try {
            if (args.length != 1) {
                throw new IllegalArgumentException("Expected 0 or 1");
            }
            final boolean enabled;
            if ("1".equals(args[0]) || "true".equalsIgnoreCase(args[0])) {
                enabled = true;
            } else if ("0".equals(args[0]) || "false".equalsIgnoreCase(args[0])) {
                enabled = false;
            } else {
                throw new IllegalArgumentException("Expected 0 or 1, got: " + args[0]);
            }

            Object binder = Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class)
                    .invoke(null, "overlay");
            if (binder == null) {
                throw new IllegalStateException("overlay service not available");
            }
            Class<?> ibinder = Class.forName("android.os.IBinder");
            Object service = Class.forName("android.content.om.IOverlayManager$Stub")
                    .getMethod("asInterface", ibinder)
                    .invoke(null, binder);
            Class<?> api = Class.forName("android.content.om.IOverlayManager");
            Object info = api.getMethod("getOverlayInfo", String.class, int.class)
                    .invoke(service, OVERLAY_PACKAGE, 0);
            if (info == null) {
                throw new IllegalStateException("Overlay not installed: " + OVERLAY_PACKAGE);
            }
            boolean current = (Boolean) info.getClass().getMethod("isEnabled").invoke(info);
            if (current != enabled) {
                boolean ok = (Boolean) api.getMethod("setEnabled", String.class, boolean.class, int.class)
                        .invoke(service, OVERLAY_PACKAGE, enabled, 0);
                if (!ok) {
                    throw new IllegalStateException("setEnabled(" + OVERLAY_PACKAGE + ", " + enabled + ") returned false");
                }
            }
            /* Best-effort toggle of the Android 14+/17 SystemUI caption overlay if installed. */
            try {
                Object suiInfo = api.getMethod("getOverlayInfo", String.class, int.class)
                        .invoke(service, SYSTEMUI_OVERLAY_PACKAGE, 0);
                if (suiInfo != null) {
                    boolean suiCurrent = (Boolean) suiInfo.getClass().getMethod("isEnabled").invoke(suiInfo);
                    if (suiCurrent != enabled) {
                        api.getMethod("setEnabled", String.class, boolean.class, int.class)
                                .invoke(service, SYSTEMUI_OVERLAY_PACKAGE, enabled, 0);
                    }
                }
            } catch (Throwable ignored) {
                // Optional on Android 13.
            }
            /* Android 14+/17 boots display 0 in fullscreen windowing mode, where
             * ActivityTaskManager.resizeTask() is ignored. Switch display 0 to
             * freeform (5) in multi-window mode and back to fullscreen (1) in full-UI. */
            try {
                Object wmBinder = Class.forName("android.os.ServiceManager")
                        .getMethod("getService", String.class)
                        .invoke(null, "window");
                if (wmBinder != null) {
                    Object wm = Class.forName("android.view.IWindowManager$Stub")
                            .getMethod("asInterface", ibinder)
                            .invoke(null, wmBinder);
                    Class<?> iwm = Class.forName("android.view.IWindowManager");
                    iwm.getMethod("setWindowingMode", int.class, int.class)
                            .invoke(wm, 0, enabled ? 5 : 1);
                }
            } catch (Throwable ignored) {
                // Best-effort: older Android versions may not expose setDisplayWindowingMode.
            }
        } catch (Exception error) {
            error.printStackTrace();
            System.exit(1);
        }
    }
}
