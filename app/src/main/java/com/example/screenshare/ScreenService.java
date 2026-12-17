package com.example.screenshare;

import android.annotation.SuppressLint;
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
import android.view.WindowManager;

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
 */
public class ScreenService extends Service {
    public static final String ACTION_START = "start";
    public static final String ACTION_STOP = "stop";
    public static final int PORT = 8080;
    public static volatile boolean running = false;

    private static final String CHANNEL = "screenshare";
    private static final int TARGET_WIDTH = 720;   // lower = faster
    private static final int JPEG_QUALITY = 60;    // lower = faster
    private static final long MIN_FRAME_MS = 66;   // ~15 fps max

    private MediaProjection projection;
    private VirtualDisplay display;
    private ImageReader reader;
    private HandlerThread thread;
    private ServerSocket server;

    private final Object lock = new Object();
    private byte[] frame;
    private long frameId = 0;
    private volatile int clients = 0;
    private long lastEncode = 0;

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

        startCapture();
        startServer();
        running = true;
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

    @SuppressWarnings("deprecation")
    private void startCapture() {
        DisplayMetrics dm = new DisplayMetrics();
        ((WindowManager) getSystemService(Context.WINDOW_SERVICE)).getDefaultDisplay().getRealMetrics(dm);
        float scale = Math.min(1f, (float) TARGET_WIDTH / Math.min(dm.widthPixels, dm.heightPixels));
        final int w = Math.max(2, (int) (dm.widthPixels * scale) / 2 * 2);
        final int h = Math.max(2, (int) (dm.heightPixels * scale) / 2 * 2);

        thread = new HandlerThread("capture");
        thread.start();
        Handler handler = new Handler(thread.getLooper());

        reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2);
        reader.setOnImageAvailableListener(r -> {
            Image img = null;
            try {
                img = r.acquireLatestImage();
                if (img == null) return;
                long now = System.currentTimeMillis();
                if (clients <= 0 || now - lastEncode < MIN_FRAME_MS) return;
                lastEncode = now;
                byte[] jpg = toJpeg(img, w, h);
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

        display = projection.createVirtualDisplay("ScreenShare", w, h, dm.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.getSurface(), null, handler);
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
                String html = "<!doctype html><html><head><meta charset=utf-8><title>Phone Screen</title>"
                        + "<meta name=viewport content='width=device-width,initial-scale=1'>"
                        + "<style>html,body{margin:0;height:100%;background:#111;display:flex;align-items:center;justify-content:center}"
                        + "img{max-height:100vh;max-width:100vw;object-fit:contain}</style></head>"
                        + "<body><img src='/stream' alt='Connecting...'></body></html>";
                byte[] body = html.getBytes(StandardCharsets.UTF_8);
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
          
