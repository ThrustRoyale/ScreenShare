package com.example.screenshare;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.util.DisplayMetrics;
import android.view.Display;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * Captures the screen (MediaProjection) and serves it as an MJPEG stream over HTTP.
 * Open http://PHONE_IP:8080 in any browser on the same network.
 * The stream follows the phone's rotation: portrait phone = portrait picture, landscape = landscape.
 */
public class ScreenService extends Service {
    public static final String ACTION_START = "start";
    public static final String ACTION_STOP = "stop";
    public static final int PORT = 8080;
    public static volatile boolean running = false;

    private static final String CHANNEL = "screenshare";
    private static final int TARGET_SHORT_SIDE = 720;  // lower = faster
    private static final int JPEG_QUALITY = 60;        // lower = faster
    private static final long MIN_FRAME_MS = 66;       // ~15 fps max

    private static final String PAGE =
            "<!doctype html><html><head><meta charset=utf-8><title>Phone Screen</title>"
            + "<meta name=viewport content='width=device-width,initial-scale=1'>"
            + "<style>"
            + "html,body{margin:0;height:100%;background:#000;overflow:hidden}"
            + "img{width:100vw;height:100vh;display:block;object-fit:contain}"
            + "body.fill img{object-fit:cover}"
            + "body.stretch img{object-fit:fill}"
            + "#bar{position:fixed;top:12px;left:50%;transform:translateX(-50%);display:flex;gap:6px;"
            + "padding:6px;background:rgba(30,30,30,.85);border-radius:10px;transition:opacity .3s;font:14px system-ui}"
            + "#bar.hide{opacity:0;pointer-events:none}"
            + "#bar button{border:0;border-radius:6px;padding:6px 14px;background:#444;color:#fff;cursor:pointer}"
            + "#bar button.on{background:#2f7bff}"
            + "</style></head><body>"
            + "<img id=v src='/stream' alt='Connecting...'>"
            + "<div id=bar>"
            + "<button data-m=fit>Fit</button><button data-m=fill>Fill</button>"
            + "<button data-m=stretch>Stretch</button><button id=fs>Fullscreen</button></div>"
            + "<script>"
            + "var b=document.body,bar=document.getElementById('bar'),t;"
            + "function set(m){b.className=(m==='fit')?'':m;"
            + "[].forEach.call(bar.querySelectorAll('[data-m]'),function(x){x.className=(x.dataset.m===m)?'on':''});"
            + "try{localStorage.setItem('mode',m)}catch(e){}}"
            + "var m='fit';try{m=localStorage.getItem('mode')||'fit'}catch(e){}"
            + "set(m);"
            + "bar.onclick=function(e){var d=e.target.dataset.m;if(d)set(d)};"
            + "document.getElementById('fs').onclick=function(){"
            + "if(document.fullscreenElement){document.exitFullscreen()}else{document.documentElement.requestFullscreen()}};"
            + "function show(){bar.className='';clearTimeout(t);t=setTimeout(function(){bar.className='hide'},3000)}"
            + "document.onmousemove=show;document.ontouchstart=show;show();"
            + "</script></body></html>";

    private MediaProjection projection;
    private VirtualDisplay display;
    private ImageReader reader;
    private HandlerThread thread;
    private Handler handler;
    private DisplayManager displayManager;
    private ServerSocket server;
    private int curW, curH;

    private final Object lock = new Object();
    private byte[] frame;
    private long frameId = 0;
    private volatile int clients = 0;
    private long lastEncode = 0;

    private final DisplayManager.DisplayListener displayListener = new DisplayManager.DisplayListener() {
        @Override
        public void onDisplayAdded(int id) {
        }

        @Override
        public void onDisplayRemoved(int id) {
        }

        @Override
        public void onDisplayChanged(int id) {
            Handler h = handler;
            if (id == Display.DEFAULT_DISPLAY && h != null) h.post(ScreenService.this::resizeIfNeeded);
        }
    };

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || ACTION_STOP.equals(intent.getAction())) {
            shutdown();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (running) return START_NOT_STICKY;

        startInForeground();

        int code = intent.getIntExtra("code", 0);
        Intent data = intent.getParcelableExtra("data");
        if (data == null) {
            stopSelf();
            return START_NOT_STICKY;
        }

        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        projection = mpm.getMediaProjection(code, data);
        projection.registerCallback(new MediaProjection.Callback() {
            @Override
            public void onStop() {
                shutdown();
                stopSelf();
            }
        }, null);

        running = true;
        startCapture();
        startServer();
        return START_NOT_STICKY;
    }

    private void startInForeground() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Screen sharing", NotificationManager.IMPORTANCE_LOW));

        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, ScreenService.class).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE);

        Notification n = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_share)
                .setContentTitle("Sharing your screen")
                .setContentText("Open http://<phone-ip>:" + PORT + " on your laptop")
                .setContentIntent(open)
                .addAction(new Notification.Action.Builder(null, "Stop", stop).build())
                .setOngoing(true)
                .build();

        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(1, n);
        }
    }

    /** Returns {width, height, dpi} for the current screen orientation, scaled down for streaming. */
    private int[] computeSize() {
        DisplayMetrics dm = new DisplayMetrics();
        Display d = displayManager.getDisplay(Display.DEFAULT_DISPLAY);
        d.getRealMetrics(dm);
        float scale = Math.min(1f, (float) TARGET_SHORT_SIDE / Math.min(dm.widthPixels, dm.heightPixels));
        int w = Math.max(2, (int) (dm.widthPixels * scale) / 2 * 2);
        int h = Math.max(2, (int) (dm.heightPixels * scale) / 2 * 2);
        return new int[]{w, h, dm.densityDpi};
    }

    private ImageReader newReader(int w, int h) {
        ImageReader r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2);
        r.setOnImageAvailableListener(ir -> {
            Image img = null;
            try {
                img = ir.acquireLatestImage();
                if (img == null) return;
                long now = System.currentTimeMillis();
                if (clients <= 0 || now - lastEncode < MIN_FRAME_MS) return;
                lastEncode = now;
                byte[] jpg = toJpeg(img, ir.getWidth(), ir.getHeight());
                synchronized (lock) {
                    frame = jpg;
                    frameId++;
                    lock.notifyAll();
                }
            } catch (Exception ignored) {
            } finally {
                if (img != null) img.close();
            }
        }, handler);
        return r;
    }

    private void startCapture() {
        displayManager = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
        thread = new HandlerThread("capture");
        thread.start();
        handler = new Handler(thread.getLooper());

        int[] s = computeSize();
        curW = s[0];
        curH = s[1];
        reader = newReader(curW, curH);
        display = projection.createVirtualDisplay("ScreenShare", curW, curH, s[2],
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.getSurface(), null, handler);
        displayManager.registerDisplayListener(displayListener, handler);
    }

    /** Called when the phone rotates: switch the capture size so portrait stays portrait and landscape stays landscape. */
    private void resizeIfNeeded() {
        try {
            if (!running || display == null) return;
            int[] s = computeSize();
            if (s[0] == curW && s[1] == curH) return;
            ImageReader old = reader;
            ImageReader nr = newReader(s[0], s[1]);
            display.resize(s[0], s[1], s[2]);
            display.setSurface(nr.getSurface());
            reader = nr;
            curW = s[0];
            curH = s[1];
            if (old != null) old.close();
        } catch (Exception ignored) {
        }
    }

    private static byte[] toJpeg(Image img, int w, int h) {
        Image.Plane p = img.getPlanes()[0];
        ByteBuffer buf = p.getBuffer();
        int pixelStride = p.getPixelStride();
        int rowPadding = p.getRowStride() - pixelStride * w;
        Bitmap bmp = Bitmap.createBitmap(w + rowPadding / pixelStride, h, Bitmap.Config.ARGB_8888);
        bmp.copyPixelsFromBuffer(buf);
        Bitmap cropped = rowPadding == 0 ? bmp : Bitmap.createBitmap(bmp, 0, 0, w, h);
        ByteArrayOutputStream out = new ByteArrayOutputStream(64 * 1024);
        cropped.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out);
        if (cropped != bmp) cropped.recycle();
        bmp.recycle();
        return out.toByteArray();
    }

    private void startServer() {
        new Thread(() -> {
            try {
                server = new ServerSocket(PORT);
                while (!server.isClosed()) {
                    final Socket s = server.accept();
                    new Thread(() -> handle(s)).start();
                }
            } catch (Exception ignored) {
            }
        }, "http-server").start();
    }

    private void handle(Socket s) {
        try {
            s.setTcpNoDelay(true);
            BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream()));
            String line = in.readLine();
            String l;
            while ((l = in.readLine()) != null && !l.isEmpty()) { /* skip headers */ }
            OutputStream out = s.getOutputStream();

            if (line != null && line.startsWith("GET /stream")) {
                stream(out);
            } else {
                byte[] body = PAGE.getBytes(StandardCharsets.UTF_8);
                out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: "
                        + body.length + "\r\nConnection: close\r\n\r\n").getBytes());
                out.write(body);
                out.flush();
            }
        } catch (Exception ignored) {
        } finally {
            try {
                s.close();
            } catch (Exception ignored) {
            }
        }
    }

    private void stream(OutputStream out) throws Exception {
        out.write(("HTTP/1.1 200 OK\r\nCache-Control: no-cache\r\nConnection: close\r\n"
                + "Content-Type: multipart/x-mixed-replace; boundary=frame\r\n\r\n").getBytes());
        out.flush();
        clients++;
        try {
            long last = -1;
            while (running) {
                byte[] f;
                synchronized (lock) {
                    // Wait up to 1s; resend the last frame if the screen is static so the browser stays alive.
                    if (frameId == last) lock.wait(1000);
                    f = frame;
                    last = frameId;
                }
                if (f == null) continue;
                out.write(("--frame\r\nContent-Type: image/jpeg\r\nContent-Length: " + f.length + "\r\n\r\n").getBytes());
                out.write(f);
                out.write("\r\n".getBytes());
                out.flush();
            }
        } finally {
            clients--;
        }
    }

    private void shutdown() {
        running = false;
        try {
            if (displayManager != null) displayManager.unregisterDisplayListener(displayListener);
        } catch (Exception ignored) {
        }
        try {
            if (server != null) server.close();
        } catch (Exception ignored) {
        }
        if (display != null) display.release();
        if (reader != null) reader.close();
        if (projection != null) {
            try {
                projection.stop();
            } catch (Exception ignored) {
            }
        }
        if (thread != null) thread.quitSafely();
        display = null;
        reader = null;
        projection = null;
        handler = null;
        synchronized (lock) {
            lock.notifyAll();
        }
    }

    @Override
    public void onDestroy() {
        shutdown();
        super.onDestroy();
    }
                                                       }
            
