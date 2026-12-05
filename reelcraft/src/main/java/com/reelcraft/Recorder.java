package com.reelcraft;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gl.Framebuffer;
import net.minecraft.client.texture.NativeImage;
import net.minecraft.client.util.ScreenshotRecorder;
import net.minecraft.text.ClickEvent;
import net.minecraft.text.Style;
import net.minecraft.text.Text;
import org.jcodec.api.awt.AWTSequenceEncoder;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

public final class Recorder {
    /** Ile klatek moze czekac na zakodowanie; jak koder nie nadaza, nadmiar jest pomijany. */
    private static final int QUEUE_SIZE = 6;
    /** Tyle trwa powiadomienie o starcie; nagrywanie zaczyna sie po nim, zeby nie wpadlo do wideo. */
    private static final long START_TOAST_MS = 2000;

    private record Frame(int[] pixels, int width, int height, long timeNs) {}

    private static volatile boolean recording = false;
    private static BlockingQueue<Frame> queue;
    private static Thread worker;
    private static long captureStartNs;
    private static long nextCaptureNs;
    private static int fps;

    private Recorder() {}

    public static boolean isRecording() {
        return recording;
    }

    public static Path videosDir() {
        return FabricLoader.getInstance().getGameDir().resolve("videos");
    }

    public static void toggle(MinecraftClient mc) {
        if (recording) {
            stop();
        } else {
            start(mc);
        }
    }

    public static void start(MinecraftClient mc) {
        if (recording) return;
        final Path file;
        try {
            Files.createDirectories(videosDir());
            String name = "minecraft_" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")) + ".mp4";
            file = videosDir().resolve(name);
        } catch (IOException e) {
            Toast.show("Nie można zapisać nagrania", "Brak dostępu do folderu videos", 0xE03C3C, 4000);
            return;
        }

        final int useFps = Config.fps;
        final int useWidth = Config.maxWidth;
        final BlockingQueue<Frame> q = new ArrayBlockingQueue<>(QUEUE_SIZE);
        final long t0 = System.nanoTime() + START_TOAST_MS * 1_000_000L;

        fps = useFps;
        queue = q;
        captureStartNs = t0;
        nextCaptureNs = t0;
        recording = true;

        worker = new Thread(() -> encodeLoop(mc, q, file, t0, useFps, useWidth), "Reelcraft-Encoder");
        worker.start();

        Toast.show("Nagrywanie włączone", "Prawy Alt = zatrzymaj", 0xE03C3C, START_TOAST_MS);
    }

    public static void stop() {
        if (!recording) return;
        recording = false;
        Toast.show("Nagrywanie wyłączone", "Zapisywanie pliku...", 0xE0A030, 2500);
        // reszta dzieje sie w watku kodujacym; na koncu pokaze sie powiadomienie "zapisane"
    }

    public static void stopAndWait() {
        recording = false;
        Thread w = worker;
        if (w != null) {
            try {
                w.join();
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Wywolywane z watku renderowania po narysowaniu kazdej klatki. */
    public static void onFrameRendered(MinecraftClient mc) {
        if (!recording) return;

        long now = System.nanoTime();
        if (now < captureStartNs || now < nextCaptureNs) return;
        long step = 1_000_000_000L / fps;
        nextCaptureNs += step;
        if (nextCaptureNs < now) nextCaptureNs = now + step;

        if (queue.remainingCapacity() == 0) return; // koder nie nadaza - pomijamy klatke

        try {
            Framebuffer fb = mc.getFramebuffer();
            try (NativeImage img = ScreenshotRecorder.takeScreenshot(fb)) {
                int w = img.getWidth();
                int h = img.getHeight();
                int[] px = new int[w * h];
                for (int y = 0; y < h; y++) {
                    for (int x = 0; x < w; x++) {
                        px[y * w + x] = img.getColorArgb(x, y);
                    }
                }
                queue.offer(new Frame(px, w, h, now));
            }
        } catch (Throwable t) {
            recording = false;
            Toast.show("Błąd nagrywania", t.getClass().getSimpleName(), 0xE03C3C, 4000);
        }
    }

    private static void encodeLoop(MinecraftClient mc, BlockingQueue<Frame> q, Path file, long t0, int fps, int maxWidth) {
        String error = null;
        try {
            AWTSequenceEncoder enc = AWTSequenceEncoder.createSequenceEncoder(file.toFile(), fps);
            BufferedImage src = null;
            BufferedImage dst = null;
            long encoded = 0;

            while (true) {
                Frame f = q.poll(100, TimeUnit.MILLISECONDS);
                if (f == null) {
                    if (!recording) break;
                    continue;
                }

                if (dst == null) {
                    int outW = f.width();
                    int outH = f.height();
                    if (outW > maxWidth) {
                        outH = Math.round(outH * (maxWidth / (float) outW));
                        outW = maxWidth;
                    }
                    outW = Math.max(16, (outW / 16) * 16);
                    outH = Math.max(16, (outH / 16) * 16);
                    dst = new BufferedImage(outW, outH, BufferedImage.TYPE_INT_RGB);
                }
                if (src == null || src.getWidth() != f.width() || src.getHeight() != f.height()) {
                    src = new BufferedImage(f.width(), f.height(), BufferedImage.TYPE_INT_RGB);
                }
                src.setRGB(0, 0, f.width(), f.height(), f.pixels(), 0, f.width());

                Graphics2D g = dst.createGraphics();
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                g.drawImage(src, 0, 0, dst.getWidth(), dst.getHeight(), null);
                g.dispose();

                // jesli klatki byly pomijane, powtorz te klatke, zeby wideo szlo w tempie rzeczywistym
                long expected = (f.timeNs() - t0) * fps / 1_000_000_000L;
                long repeats = Math.max(1, Math.min(expected - encoded, 4));
                for (long i = 0; i < repeats; i++) {
                    enc.encodeImage(dst);
                    encoded++;
                }
            }
            enc.finish();
        } catch (Throwable t) {
            error = t.toString();
        }

        final String err = error;
        mc.execute(() -> {
            if (err != null) {
                Toast.show("Błąd kodowania", err.length() > 40 ? err.substring(0, 40) : err, 0xE03C3C, 5000);
            } else {
                Toast.show("Nagranie zapisane", file.getFileName().toString(), 0x4CAF50, 4000);
                Text link = Text.literal(file.toString()).setStyle(Style.EMPTY
                        .withUnderline(true)
                        .withClickEvent(new ClickEvent(ClickEvent.Action.OPEN_FILE, file.toString())));
                mc.inGameHud.getChatHud().addMessage(Text.literal("[Reelcraft] Zapisano: ").append(link));
            }
        });
    }
}
