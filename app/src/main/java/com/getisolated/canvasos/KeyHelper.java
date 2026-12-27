package com.getisolated.canvasos;

import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.MessageDigest;
import java.util.HashMap;

/**
 * Local addition: key presses for the Apple TV Remote bridge ({@link AppleRemote}) when another
 * app is in front. An app may not press keys into other apps; the debug shell may. So this class
 * is run by the shell, out of canvasOS's own APK:
 *   CLASSPATH=<apk> CANVAS_KEY_TOKEN_FILE=<file> app_process / com.getisolated.canvasos.KeyHelper <port>
 * It listens on the TV's own loopback only, and a connection must first say "auth <token>", the
 * token canvasOS keeps in its private settings and leaves in that file, read here once and deleted. Then, one line per command, answered OK or ERR:
 *   press <code> | down <code> | up <code> | quit
 *   ime                    is the TV's keyboard on screen (a text field is being filled)? "OK 1" or "OK 0"
 *   edit <n> <base64 text> n presses of Delete, then the text typed as keys
 * Framework classes only: no Kotlin, nothing else of the app.
 */
public class KeyHelper {
    private static Object im;
    private static Method inject;
    private static final HashMap<Integer, Long> downAt = new HashMap<>();

    private static void key(int action, int code) throws Exception {
        long now = SystemClock.uptimeMillis();
        long down = now;
        if (action == KeyEvent.ACTION_DOWN) downAt.put(code, now);
        else { Long d = downAt.remove(code); if (d != null) down = d; }
        KeyEvent e = new KeyEvent(down, now, action, code, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0,
                KeyEvent.FLAG_FROM_SYSTEM, InputDevice.SOURCE_KEYBOARD);
        inject.invoke(im, e, 0); // 0: do not wait for the app to handle it
    }

    private static android.os.IBinder imm;

    /** Whether the TV's on-screen keyboard is up, from the input method service's own report (what "dumpsys input_method" prints). */
    private static boolean keyboardShown() throws Exception {
        if (imm == null || !imm.isBinderAlive())
            imm = (android.os.IBinder) Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, "input_method");
        final android.os.ParcelFileDescriptor[] pipe = android.os.ParcelFileDescriptor.createPipe();
        final StringBuilder text = new StringBuilder();
        Thread reader = new Thread(new Runnable() {
            @Override public void run() {
                try (java.io.InputStream in = new android.os.ParcelFileDescriptor.AutoCloseInputStream(pipe[0])) {
                    byte[] b = new byte[8192];
                    int n;
                    while ((n = in.read(b)) > 0 && text.length() < 400000) text.append(new String(b, 0, n, "ISO-8859-1"));
                } catch (Exception ignored) { }
            }
        });
        reader.start();
        try { imm.dump(pipe[1].getFileDescriptor(), new String[0]); } finally { pipe[1].close(); }
        reader.join(1500);
        return text.indexOf("mInputShown=true") >= 0;
    }

    /** [delete] presses of Delete, then [add] as the keys a keyboard would send; a character no key gives is left out. */
    private static void edit(int delete, String add) throws Exception {
        for (int i = 0; i < delete; i++) {
            typed(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL));
            typed(new KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL));
        }
        KeyCharacterMap map = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD);
        for (char ch : add.toCharArray()) {
            KeyEvent[] events = map.getEvents(new char[] { ch });
            if (events != null) for (KeyEvent e : events) typed(e);
        }
    }

    private static void typed(KeyEvent e) throws Exception {
        long now = SystemClock.uptimeMillis();
        KeyEvent k = new KeyEvent(now, now, e.getAction(), e.getKeyCode(), 0, e.getMetaState(), KeyCharacterMap.VIRTUAL_KEYBOARD, 0,
                KeyEvent.FLAG_FROM_SYSTEM, InputDevice.SOURCE_KEYBOARD);
        inject.invoke(im, k, 2); // 2: one after the other, each when the last was taken
    }

    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(args[0]);
        String token = null;
        java.io.File file = new java.io.File(String.valueOf(System.getenv("CANVAS_KEY_TOKEN_FILE")));
        try (BufferedReader r = new BufferedReader(new java.io.FileReader(file))) { token = r.readLine(); } catch (Exception ignored) { }
        file.delete();
        if (token == null || token.length() < 32) { System.err.println("no token"); System.exit(2); }
        byte[] want = ("auth " + token).getBytes("UTF-8");
        Class<?> c = Class.forName("android.hardware.input.InputManager");
        im = c.getMethod("getInstance").invoke(null);
        inject = c.getMethod("injectInputEvent", InputEvent.class, int.class);
        ServerSocket ss = new ServerSocket(port, 2, InetAddress.getByName("127.0.0.1"));
        while (true) {
            try (Socket s = ss.accept()) {
                s.setTcpNoDelay(true);
                BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), "UTF-8"));
                OutputStream out = s.getOutputStream();
                String first = in.readLine();
                if (first == null || !MessageDigest.isEqual(first.getBytes("UTF-8"), want)) {
                    Thread.sleep(500);
                    continue;
                }
                out.write("OK\n".getBytes());
                out.flush();
                String line;
                while ((line = in.readLine()) != null) {
                    String[] p = line.trim().split(" ");
                    String reply = "OK\n";
                    try {
                        if (p[0].equals("quit")) { out.write(reply.getBytes()); out.flush(); System.exit(0); }
                        if (p[0].equals("ime")) { out.write((keyboardShown() ? "OK 1\n" : "OK 0\n").getBytes()); out.flush(); continue; }
                        if (p[0].equals("edit")) {
                            int n = Integer.parseInt(p[1]);
                            if (n < 0 || n > 1024) throw new IllegalArgumentException();
                            edit(n, p.length > 2 ? new String(android.util.Base64.decode(p[2], android.util.Base64.DEFAULT), "UTF-8") : "");
                            out.write(reply.getBytes()); out.flush(); continue;
                        }
                        int code = Integer.parseInt(p[1]);
                        if (code < 1 || code > 300) throw new IllegalArgumentException();
                        if (p[0].equals("press")) { key(KeyEvent.ACTION_DOWN, code); key(KeyEvent.ACTION_UP, code); }
                        else if (p[0].equals("down")) key(KeyEvent.ACTION_DOWN, code);
                        else if (p[0].equals("up")) key(KeyEvent.ACTION_UP, code);
                        else reply = "ERR\n";
                    } catch (Exception e) { reply = "ERR\n"; }
                    out.write(reply.getBytes());
                    out.flush();
                }
            } catch (Exception ignored) { }
        }
    }
}
