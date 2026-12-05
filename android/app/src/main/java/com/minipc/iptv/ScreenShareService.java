package com.minipc.iptv;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;

/**
 * Screen sharing for diagnosis: captures the display with MediaProjection and
 * serves MJPEG on :8100, viewable in Safari on the same network (or over the
 * box's WireGuard tunnel at 10.66.66.15).
 */
public class ScreenShareService extends Service {

    public static final int PORT = 8100;
    private static final String TAG = "SCREENSHARE";
    private static final String CHANNEL = "screenshare";

    private static volatile byte[] latest;
    private static volatile boolean running;

    private MediaProjection projection;
    private VirtualDisplay display;
    private ImageReader reader;
    private ServerSocket server;

    public static boolean isRunning() {
        return running;
    }

    public static byte[] latestFrame() {
        return latest;
    }

    public static void start(Context c, int resultCode, Intent data) {
        Intent i = new Intent(c, ScreenShareService.class);
        i.setAction("start");
        i.putExtra("code", resultCode);
        i.putExtra("data", data);
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
        else c.startService(i);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) return START_NOT_STICKY;
        if (running) return START_STICKY;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(new NotificationChannel(
                    CHANNEL, "Screen sharing", NotificationManager.IMPORTANCE_LOW));
            Notification n = new Notification.Builder(this, CHANNEL)
                    .setContentTitle("Screen sharing")
                    .setContentText("http://" + hostIp() + ":" + PORT + "/")
                    .setSmallIcon(android.R.drawable.ic_menu_camera)
                    .build();
            startForeground(42, n);
        }

        int code = intent.getIntExtra("code", 0);
        Intent data = intent.getParcelableExtra("data");
        if (data == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        MediaProjectionManager mpm =
                (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        projection = mpm.getMediaProjection(code, data);
        if (projection == null) {
            stopSelf();
            return START_NOT_STICKY;
        }

        int w = 640;
        int h = 360;
        try {
            android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
            float scale = 640f / dm.widthPixels;
            w = 640;
            h = Math.max(2, (int) (dm.heightPixels * scale));
        } catch (Exception ignored) {
        }

        final int fw = w;
        final int fh = h;
        reader = ImageReader.newInstance(fw, fh, PixelFormat.RGBA_8888, 2);
        display = projection.createVirtualDisplay("iptv-screen", fw, fh,
                getResources().getDisplayMetrics().densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.getSurface(),
                null, null);

        reader.setOnImageAvailableListener(r -> {
            Image img = null;
            try {
                img = r.acquireLatestImage();
                if (img == null) return;
                Image.Plane plane = img.getPlanes()[0];
                ByteBuffer buf = plane.getBuffer();
                int pixelStride = plane.getPixelStride();
                int rowStride = plane.getRowStride();
                int rowPadding = rowStride - pixelStride * fw;
                Bitmap bmp = Bitmap.createBitmap(fw + rowPadding / pixelStride, fh,
                        Bitmap.Config.ARGB_8888);
                bmp.copyPixelsFromBuffer(buf);
                Bitmap out = Bitmap.createBitmap(bmp, 0, 0, fw, fh);
                ByteArrayOutputStream os = new ByteArrayOutputStream();
                out.compress(Bitmap.CompressFormat.JPEG, 55, os);
                latest = os.toByteArray();
                bmp.recycle();
                if (out != bmp) out.recycle();
            } catch (Exception e) {
                Log.w(TAG, "frame failed", e);
            } finally {
                if (img != null) img.close();
            }
        }, null);

        running = true;
        startServer();
        Log.i(TAG, "sharing on port " + PORT);
        return START_STICKY;
    }

    private void startServer() {
        new Thread(() -> {
            try {
                server = new ServerSocket();
                server.setReuseAddress(true);
                server.bind(new InetSocketAddress(PORT));
                while (!server.isClosed()) {
                    Socket s = server.accept();
                    new Thread(() -> handle(s), "mjpeg-conn").start();
                }
            } catch (Exception e) {
                Log.w(TAG, "server stopped", e);
            }
        }, "mjpeg").start();
    }

    private void handle(Socket s) {
        try (Socket socket = s) {
            socket.setSoTimeout(5000);
            java.io.BufferedReader in = new java.io.BufferedReader(
                    new java.io.InputStreamReader(socket.getInputStream()));
            String request = in.readLine();
            if (request == null) return;
            OutputStream out = socket.getOutputStream();
            if (request.contains("/snap")) {
                byte[] frame = latest;
                if (frame == null) {
                    out.write("HTTP/1.1 503 No frame\r\n\r\n".getBytes("UTF-8"));
                    return;
                }
                out.write(("HTTP/1.1 200 OK\r\nContent-Type: image/jpeg\r\nContent-Length: "
                        + frame.length + "\r\nConnection: close\r\n\r\n").getBytes("UTF-8"));
                out.write(frame);
                out.flush();
                return;
            }
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: multipart/x-mixed-replace;"
                    + " boundary=frame\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n")
                    .getBytes("UTF-8"));
            while (running) {
                byte[] frame = latest;
                if (frame != null) {
                    out.write("--frame\r\nContent-Type: image/jpeg\r\nContent-Length: "
                            .getBytes("UTF-8"));
                    out.write((frame.length + "\r\n\r\n").getBytes("UTF-8"));
                    out.write(frame);
                    out.write("\r\n".getBytes("UTF-8"));
                    out.flush();
                }
                Thread.sleep(200);
            }
        } catch (Exception ignored) {
        }
    }

    private String hostIp() {
        try {
            for (java.net.NetworkInterface ni :
                    java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces())) {
                for (java.net.InetAddress a :
                        java.util.Collections.list(ni.getInetAddresses())) {
                    if (!a.isLoopbackAddress() && a instanceof java.net.Inet4Address) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return "box";
    }

    @Override
    public void onDestroy() {
        running = false;
        latest = null;
        try {
            if (server != null) server.close();
        } catch (Exception ignored) {
        }
        if (display != null) display.release();
        if (reader != null) reader.close();
        if (projection != null) projection.stop();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
