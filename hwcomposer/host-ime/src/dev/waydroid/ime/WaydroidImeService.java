package dev.waydroid.ime;

import android.graphics.Matrix;
import android.inputmethodservice.InputMethodService;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.Log;
import android.view.inputmethod.CursorAnchorInfo;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class WaydroidImeService extends InputMethodService {
    private static final String TAG = "WaydroidHostIME";
    private static final String SOCKET_NAME = "waydroid_ime";
    private static final int MAX_PAYLOAD = 65536;

    // Android IME -> hwcomposer
    private static final int MSG_ENABLE = 0x01;
    private static final int MSG_DISABLE = 0x02;
    private static final int MSG_CURSOR_RECT = 0x03;

    // hwcomposer -> Android IME
    private static final int MSG_COMMIT = 0x10;
    private static final int MSG_PREEDIT = 0x11;
    private static final int MSG_DELETE_SURROUNDING = 0x12;
    private static final int MSG_RESET = 0x13;

    // zwp_text_input_v3 content_hint bitmask
    private static final int HINT_NONE = 0x0;
    private static final int HINT_HIDDEN_TEXT = 0x20;
    private static final int HINT_SENSITIVE_DATA = 0x40;

    // zwp_text_input_v3 content_purpose enum
    private static final int PURPOSE_NORMAL = 0;
    private static final int PURPOSE_NUMBER = 3;
    private static final int PURPOSE_PHONE = 4;
    private static final int PURPOSE_URL = 5;
    private static final int PURPOSE_EMAIL = 6;
    private static final int PURPOSE_PASSWORD = 8;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService writeExecutor = Executors.newSingleThreadExecutor();
    private final Object socketLock = new Object();

    private volatile boolean destroyed = false;
    private LocalSocket socket;
    private DataOutputStream outStream;
    private Thread readerThread;

    // Guarded by main thread (except volatile reads on reconnect)
    private volatile boolean inputActive = false;
    private volatile int currentHint = HINT_NONE;
    private volatile int currentPurpose = PURPOSE_NORMAL;
    private boolean isComposing = false;
    private int lastCursorX = Integer.MIN_VALUE;
    private int lastCursorY = Integer.MIN_VALUE;
    private int lastCursorW = Integer.MIN_VALUE;
    private int lastCursorH = Integer.MIN_VALUE;

    @Override
    public void onCreate() {
        super.onCreate();
        Log.i(TAG, "WaydroidHostIME created");
        readerThread = new Thread(this::socketLoop, "WaydroidImeReader");
        readerThread.setDaemon(true);
        readerThread.start();
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        closeSocket();
        if (readerThread != null) {
            readerThread.interrupt();
        }
        writeExecutor.shutdownNow();
        super.onDestroy();
    }

    @Override
    public boolean onEvaluateInputViewShown() {
        return false;
    }

    @Override
    public boolean onEvaluateFullscreenMode() {
        return false;
    }

    @Override
    public void onStartInput(EditorInfo attribute, boolean restarting) {
        super.onStartInput(attribute, restarting);
        isComposing = false;
        lastCursorX = Integer.MIN_VALUE;

        if (attribute != null && attribute.inputType != InputType.TYPE_NULL) {
            int[] hp = mapInputType(attribute.inputType);
            currentHint = hp[0];
            currentPurpose = hp[1];
            inputActive = true;
            sendEnable(currentHint, currentPurpose);

            InputConnection ic = getCurrentInputConnection();
            if (ic != null) {
                ic.requestCursorUpdates(
                        InputConnection.CURSOR_UPDATE_IMMEDIATE | InputConnection.CURSOR_UPDATE_MONITOR);
            }
        } else {
            inputActive = false;
            sendDisable();
        }
    }

    @Override
    public void onFinishInput() {
        super.onFinishInput();
        isComposing = false;
        inputActive = false;
        lastCursorX = Integer.MIN_VALUE;
        sendDisable();
    }

    @Override
    public void onUpdateCursorAnchorInfo(CursorAnchorInfo info) {
        super.onUpdateCursorAnchorInfo(info);
        if (!inputActive || info == null) {
            return;
        }
        float x = info.getInsertionMarkerHorizontal();
        float top = info.getInsertionMarkerTop();
        float bottom = info.getInsertionMarkerBottom();
        if (Float.isNaN(x) || Float.isNaN(top) || Float.isNaN(bottom)) {
            return;
        }
        Matrix m = info.getMatrix();
        float[] pts = new float[] { x, top, x, bottom };
        if (m != null) {
            m.mapPoints(pts);
        }
        int rx = Math.round(pts[0]);
        int ry = Math.round(pts[1]);
        int rw = 1;
        int rh = Math.max(1, Math.round(pts[3] - pts[1]));
        if (rx == lastCursorX && ry == lastCursorY && rw == lastCursorW && rh == lastCursorH) {
            return;
        }
        lastCursorX = rx;
        lastCursorY = ry;
        lastCursorW = rw;
        lastCursorH = rh;
        sendCursorRect(rx, ry, rw, rh);
    }

    private static int[] mapInputType(int inputType) {
        int cls = inputType & InputType.TYPE_MASK_CLASS;
        int variation = inputType & InputType.TYPE_MASK_VARIATION;
        int hint = HINT_NONE;
        int purpose = PURPOSE_NORMAL;

        if (cls == InputType.TYPE_CLASS_NUMBER) {
            if (variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD) {
                hint = HINT_HIDDEN_TEXT | HINT_SENSITIVE_DATA;
                purpose = PURPOSE_PASSWORD;
            } else {
                purpose = PURPOSE_NUMBER;
            }
        } else if (cls == InputType.TYPE_CLASS_PHONE) {
            purpose = PURPOSE_PHONE;
        } else if (cls == InputType.TYPE_CLASS_TEXT) {
            if (variation == InputType.TYPE_TEXT_VARIATION_PASSWORD
                    || variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                    || variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD) {
                hint = HINT_HIDDEN_TEXT | HINT_SENSITIVE_DATA;
                purpose = PURPOSE_PASSWORD;
            } else if (variation == InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
                    || variation == InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS) {
                purpose = PURPOSE_EMAIL;
            } else if (variation == InputType.TYPE_TEXT_VARIATION_URI) {
                purpose = PURPOSE_URL;
            }
        }
        return new int[] { hint, purpose };
    }

    private void socketLoop() {
        while (!destroyed) {
            LocalSocket s = null;
            try {
                s = new LocalSocket(LocalSocket.SOCKET_STREAM);
                s.connect(new LocalSocketAddress(SOCKET_NAME, LocalSocketAddress.Namespace.ABSTRACT));
                DataInputStream in = new DataInputStream(s.getInputStream());
                DataOutputStream out = new DataOutputStream(s.getOutputStream());
                synchronized (socketLock) {
                    socket = s;
                    outStream = out;
                }
                Log.i(TAG, "Connected to @" + SOCKET_NAME);
                if (inputActive) {
                    sendEnable(currentHint, currentPurpose);
                }

                while (!destroyed) {
                    int type = in.readUnsignedByte();
                    int len = in.readInt();
                    if (len < 0 || len > MAX_PAYLOAD) {
                        throw new IOException("Invalid packet length: " + len);
                    }
                    byte[] payload = new byte[len];
                    if (len > 0) {
                        in.readFully(payload);
                    }
                    dispatchIncoming(type, payload);
                }
            } catch (EOFException e) {
                Log.i(TAG, "Disconnected from @" + SOCKET_NAME + " (EOF)");
            } catch (IOException e) {
                if (!destroyed) {
                    Log.w(TAG, "Socket error on @" + SOCKET_NAME + ": " + e.getMessage());
                }
            } finally {
                closeSocket();
                if (s != null) {
                    try { s.close(); } catch (IOException ignored) {}
                }
            }
            if (!destroyed) {
                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    break;
                }
            }
        }
    }

    private void closeSocket() {
        synchronized (socketLock) {
            if (socket != null) {
                try { socket.close(); } catch (IOException ignored) {}
                socket = null;
            }
            outStream = null;
        }
    }

    private void sendPacket(int type, byte[] payload) {
        writeExecutor.execute(() -> {
            synchronized (socketLock) {
                if (outStream == null) {
                    return;
                }
                try {
                    outStream.writeByte(type);
                    outStream.writeInt(payload != null ? payload.length : 0);
                    if (payload != null && payload.length > 0) {
                        outStream.write(payload);
                    }
                    outStream.flush();
                } catch (IOException e) {
                    Log.w(TAG, "Write failed: " + e.getMessage());
                    closeSocket();
                }
            }
        });
    }

    private void sendEnable(int hint, int purpose) {
        byte[] buf = new byte[8];
        putIntBE(buf, 0, hint);
        putIntBE(buf, 4, purpose);
        sendPacket(MSG_ENABLE, buf);
    }

    private void sendDisable() {
        sendPacket(MSG_DISABLE, null);
    }

    private void sendCursorRect(int x, int y, int w, int h) {
        byte[] buf = new byte[16];
        putIntBE(buf, 0, x);
        putIntBE(buf, 4, y);
        putIntBE(buf, 8, w);
        putIntBE(buf, 12, h);
        sendPacket(MSG_CURSOR_RECT, buf);
    }

    private static void putIntBE(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 24);
        b[off + 1] = (byte) (v >>> 16);
        b[off + 2] = (byte) (v >>> 8);
        b[off + 3] = (byte) v;
    }

    private static int getIntBE(byte[] b, int off) {
        return ((b[off] & 0xff) << 24)
                | ((b[off + 1] & 0xff) << 16)
                | ((b[off + 2] & 0xff) << 8)
                | (b[off + 3] & 0xff);
    }

    private void dispatchIncoming(int type, byte[] payload) {
        switch (type) {
            case MSG_COMMIT: {
                String text = new String(payload, StandardCharsets.UTF_8);
                mainHandler.post(() -> {
                    InputConnection ic = getCurrentInputConnection();
                    if (ic != null) {
                        ic.commitText(text, 1);
                        isComposing = false;
                    }
                });
                break;
            }
            case MSG_PREEDIT: {
                if (payload.length < 8) {
                    return;
                }
                String text = new String(payload, 8, payload.length - 8, StandardCharsets.UTF_8);
                mainHandler.post(() -> {
                    InputConnection ic = getCurrentInputConnection();
                    if (ic == null) {
                        return;
                    }
                    if (text.isEmpty()) {
                        if (isComposing) {
                            ic.setComposingText("", 1);
                            isComposing = false;
                        }
                    } else {
                        ic.setComposingText(text, 1);
                        isComposing = true;
                    }
                });
                break;
            }
            case MSG_DELETE_SURROUNDING: {
                if (payload.length < 8) {
                    return;
                }
                int beforeBytes = getIntBE(payload, 0);
                int afterBytes = getIntBE(payload, 4);
                mainHandler.post(() -> {
                    InputConnection ic = getCurrentInputConnection();
                    if (ic == null) {
                        return;
                    }
                    int beforeChars = utf8BytesToCharsBefore(ic, beforeBytes);
                    int afterChars = utf8BytesToCharsAfter(ic, afterBytes);
                    if (beforeChars > 0 || afterChars > 0) {
                        ic.deleteSurroundingText(beforeChars, afterChars);
                    }
                });
                break;
            }
            case MSG_RESET: {
                mainHandler.post(() -> {
                    InputConnection ic = getCurrentInputConnection();
                    if (ic != null && isComposing) {
                        ic.finishComposingText();
                        isComposing = false;
                    }
                });
                break;
            }
            default:
                break;
        }
    }

    private static int utf8BytesToCharsBefore(InputConnection ic, int byteLen) {
        if (byteLen <= 0) return 0;
        CharSequence cs = ic.getTextBeforeCursor(byteLen, 0);
        if (cs == null || cs.length() == 0) return 0;
        int bytes = 0;
        int chars = 0;
        for (int i = cs.length() - 1; i >= 0 && bytes < byteLen; ) {
            int cp = Character.codePointBefore(cs, i + 1);
            int cc = Character.charCount(cp);
            bytes += utf8Len(cp);
            chars += cc;
            i -= cc;
        }
        return chars;
    }

    private static int utf8BytesToCharsAfter(InputConnection ic, int byteLen) {
        if (byteLen <= 0) return 0;
        CharSequence cs = ic.getTextAfterCursor(byteLen, 0);
        if (cs == null || cs.length() == 0) return 0;
        int bytes = 0;
        int chars = 0;
        for (int i = 0; i < cs.length() && bytes < byteLen; ) {
            int cp = Character.codePointAt(cs, i);
            int cc = Character.charCount(cp);
            bytes += utf8Len(cp);
            chars += cc;
            i += cc;
        }
        return chars;
    }

    private static int utf8Len(int cp) {
        if (cp <= 0x7F) return 1;
        if (cp <= 0x7FF) return 2;
        if (cp <= 0xFFFF) return 3;
        return 4;
    }
}
