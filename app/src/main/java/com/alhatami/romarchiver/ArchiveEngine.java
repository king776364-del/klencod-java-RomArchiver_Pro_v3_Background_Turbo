package com.alhatami.romarchiver;

import android.os.Process;
import android.os.SystemClock;

import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry;
import org.apache.commons.compress.archivers.sevenz.SevenZMethod;
import org.apache.commons.compress.archivers.sevenz.SevenZMethodConfiguration;
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.compressors.xz.XZCompressorOutputStream;
import org.tukaani.xz.LZMA2Options;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.LongBuffer;
import java.text.DecimalFormat;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * محرك الضغط (بدون أي اعتماد على الواجهة) - يعمل داخل خدمة أمامية.
 * خط إنتاج متوازي: خيط يحوّل Raw->Sparse للملف التالي بينما الخيط الرئيسي يضغط الملف الحالي.
 */
public class ArchiveEngine {

    public interface Listener {
        void onLog(String msg);
        void onProgress(long doneBytes, long totalBytes, String status);
    }

    public static class Config {
        public File target;
        public boolean folderMode;
        public File outDir;
        public int formatIdx;      // 0=7z, 1=tar.xz, 2=zip
        public int modeIdx;        // 0=متوازن, 1=أقصى ضغط, 2=سرعة قصوى, 3=تخزين فقط (بدون ضغط)
        public boolean convertSparse;
        public boolean skipUserdata;
    }

    public static class Result {
        public File archive;
        public long originalBytes;
        public long compressedBytes;
    }

    private static class Planned {
        final File file;
        final String path;
        final long size;
        final boolean convert;
        Planned(File file, String path, long size, boolean convert) {
            this.file = file; this.path = path; this.size = size; this.convert = convert;
        }
    }

    private static class Ready {
        final File file;
        final String path;
        final boolean temp;
        final long size;
        Ready(File file, String path, boolean temp, long size) {
            this.file = file; this.path = path; this.temp = temp; this.size = size;
        }
    }

    private static class Failure {
        final Throwable error;
        Failure(Throwable error) { this.error = error; }
    }

    private interface Sink {
        void add(Ready r, int index, int total) throws IOException;
        void finish() throws IOException;
        void close();
    }

    private static final Object END = new Object();

    private static final int IO_BUFFER_SIZE = 1024 * 1024;

    // ثوابت Android Sparse Image
    private static final int SPARSE_HEADER_MAGIC = 0xed26ff3a;
    private static final short SPARSE_MAJOR_VERSION = 1;
    private static final short SPARSE_MINOR_VERSION = 0;
    private static final short SPARSE_FILE_HDR_SZ = 28;
    private static final short SPARSE_CHUNK_HDR_SZ = 12;
    private static final short CHUNK_TYPE_RAW = (short) 0xCAC1;
    private static final short CHUNK_TYPE_DONT_CARE = (short) 0xCAC3;
    private static final int SPARSE_BLOCK_SIZE = 4096;
    private static final int RAW_RUN_MAX_BLOCKS = 2048; // 8 ميجابايت في الذاكرة بدل ملف مؤقت

    private final Listener listener;
    private volatile boolean cancelled = false;
    private volatile boolean stopWorkers = false;

    private long totalWork = 1L;
    private long processed = 0L;
    private long lastReportMs = 0L;

    public ArchiveEngine(Listener listener) {
        this.listener = listener;
    }

    public void cancel() {
        cancelled = true;
    }

    private void checkCancel() throws IOException {
        if (cancelled) throw new IOException("تم إيقاف العملية بواسطة المستخدم.");
    }

    private synchronized void addProgress(long delta, String status) {
        processed += delta;
        if (processed > totalWork) processed = totalWork;
        long now = SystemClock.elapsedRealtime();
        if (now - lastReportMs >= 250 || processed >= totalWork) {
            lastReportMs = now;
            listener.onProgress(processed, totalWork, status);
        }
    }

    private synchronized void shrinkTotal(long delta) {
        totalWork = Math.max(1L, totalWork - delta);
    }

    // ==================== التشغيل الرئيسي ====================
    public Result run(Config cfg) throws Exception {
        if (!cfg.outDir.exists() && !cfg.outDir.mkdirs()) {
            throw new IOException("تعذر إنشاء مجلد الإخراج: " + cfg.outDir.getAbsolutePath());
        }

        List<File> rawFiles = new ArrayList<File>();
        if (cfg.folderMode) collectFilesRecursive(cfg.target, rawFiles);
        else rawFiles.add(cfg.target);
        if (rawFiles.isEmpty()) throw new IOException("المجلد المحدد فارغ ولا يحتوي على ملفات.");

        final List<Planned> plan = new ArrayList<Planned>();
        long totalOriginal = 0L;
        long scanBytes = 0L;
        for (File f : rawFiles) {
            String lower = f.getName().toLowerCase(Locale.US);
            if (cfg.skipUserdata && (lower.startsWith("userdata") || lower.startsWith("cache")
                    || lower.startsWith("metadata") || lower.equals("sdc.img"))) {
                listener.onLog("تم تخطي القسم غير الضروري: " + f.getName() + " (" + formatBytes(f.length()) + ")");
                continue;
            }
            long len = f.length();
            boolean convert = cfg.convertSparse && lower.endsWith(".img")
                    && len >= 32L * 1024L * 1024L && (len % SPARSE_BLOCK_SIZE) == 0
                    && !isAlreadySparseImage(f);
            String rel = cfg.folderMode ? getRelativePath(cfg.target, f) : f.getName();
            plan.add(new Planned(f, rel, len, convert));
            totalOriginal += len;
            if (convert) scanBytes += len;
        }
        if (plan.isEmpty()) throw new IOException("لا توجد ملفات متبقية بعد التصفية.");

        Collections.sort(plan, new Comparator<Planned>() {
            @Override
            public int compare(Planned a, Planned b) {
                return a.path.compareTo(b.path);
            }
        });

        synchronized (this) {
            totalWork = Math.max(1L, scanBytes + totalOriginal);
            processed = 0L;
        }
        listener.onLog("عدد الملفات: " + plan.size() + " | الحجم الأصلي: " + formatBytes(totalOriginal));

        final int modeIdx = cfg.modeIdx;
        final int lzmaPreset = (modeIdx == 1) ? 7 : ((modeIdx == 0) ? 4 : 0);
        final int zipLevel = (modeIdx == 1) ? 9 : ((modeIdx == 0) ? 6 : ((modeIdx == 2) ? 1 : 0));

        String timestamp = new SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(new Date());
        String baseTitle = cfg.target.getName();
        int dot = baseTitle.lastIndexOf('.');
        if (!cfg.folderMode && dot > 0) baseTitle = baseTitle.substring(0, dot);

        String ext;
        if (cfg.formatIdx == 0) ext = ".7z";
        else if (cfg.formatIdx == 1) ext = (modeIdx == 3) ? ".tar" : ".tar.xz";
        else ext = ".zip";
        File archive = new File(cfg.outDir, baseTitle + "_" + timestamp + ext);

        // مجلد العمل المؤقت داخل مجلد الإخراج (مساحة أكبر من كاش التطبيق)
        final File workDir = new File(cfg.outDir, ".tmp_work_" + System.currentTimeMillis());
        workDir.mkdirs();

        stopWorkers = false;
        final BlockingQueue<Object> queue = new ArrayBlockingQueue<Object>(1);

        // ---- الخيط المنتج: تحويل Raw -> Sparse للملف التالي مسبقاً ----
        Thread producer = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY);
                } catch (Throwable ignored) {
                }
                try {
                    int idx = 0;
                    for (Planned p : plan) {
                        if (stopWorkers) return;
                        idx++;
                        Ready r;
                        if (p.convert) {
                            listener.onLog("إزالة الكتل الفارغة (Raw -> Sparse): " + p.path);
                            File sp = new File(workDir, idx + ".sparse");
                            long sz = convertRawToSparse(p.file, sp, "إزالة الفراغات من " + p.path);
                            if (sz > 0 && sz < p.size) {
                                listener.onLog("تم تقليص " + p.path + " من " + formatBytes(p.size) + " إلى " + formatBytes(sz));
                                shrinkTotal(p.size - sz);
                                r = new Ready(sp, p.path, true, sz);
                            } else {
                                if (sp.exists()) sp.delete();
                                if (sz < 0) shrinkTotal(p.size);
                                r = new Ready(p.file, p.path, false, p.size);
                            }
                        } else {
                            r = new Ready(p.file, p.path, false, p.size);
                        }
                        if (!put(queue, r)) return;
                    }
                    put(queue, END);
                } catch (Throwable t) {
                    put(queue, new Failure(t));
                }
            }
        }, "archiver-sparse");

        Sink sink = null;
        boolean ok = false;
        try {
            if (cfg.formatIdx == 0) {
                listener.onLog("بدء الضغط بصيغة 7z" + (modeIdx == 3 ? " (تخزين بدون ضغط)..." : " (LZMA2)..."));
                sink = new SevenZSink(archive, modeIdx, lzmaPreset);
            } else if (cfg.formatIdx == 1) {
                listener.onLog(modeIdx == 3 ? "بدء التجميع بصيغة TAR (بدون ضغط)..." : "بدء الضغط بصيغة TAR.XZ (LZMA2)...");
                sink = new TarSink(archive, modeIdx != 3, lzmaPreset);
            } else {
                listener.onLog("بدء الضغط بصيغة ZIP...");
                sink = new ZipSink(archive, zipLevel);
            }

            producer.start();
            int done = 0;
            int total = plan.size();
            while (true) {
                checkCancel();
                Object o = queue.poll(300, TimeUnit.MILLISECONDS);
                if (o == null) {
                    if (!producer.isAlive() && queue.isEmpty()) {
                        throw new IOException("توقف معالج الصور بشكل غير متوقع.");
                    }
                    continue;
                }
                if (o == END) break;
                if (o instanceof Failure) {
                    Throwable t = ((Failure) o).error;
                    if (t instanceof IOException) throw (IOException) t;
                    throw new IOException(String.valueOf(t), t);
                }
                Ready r = (Ready) o;
                done++;
                sink.add(r, done, total);
                if (r.temp) r.file.delete();
            }
            sink.finish();
            ok = true;
        } finally {
            stopWorkers = true;
            producer.interrupt();
            if (sink != null) sink.close();
            try { producer.join(5000); } catch (InterruptedException ignored) {}
            deleteRecursive(workDir);
            if (!ok && archive.exists()) archive.delete();
        }

        Result res = new Result();
        res.archive = archive;
        res.originalBytes = totalOriginal;
        res.compressedBytes = archive.length();
        return res;
    }

    private boolean put(BlockingQueue<Object> q, Object o) {
        try {
            while (!stopWorkers) {
                if (q.offer(o, 300, TimeUnit.MILLISECONDS)) return true;
            }
        } catch (InterruptedException ignored) {
        }
        return false;
    }

    // ==================== Raw -> Sparse (تمريرة واحدة، بدون ملفات مؤقتة وسيطة) ====================
    private long convertRawToSparse(File rawFile, File sparseFile, String label) throws IOException {
        long fileLen = rawFile.length();
        if (fileLen <= 0 || (fileLen % SPARSE_BLOCK_SIZE) != 0) return -1L;
        long totalBlocksL = fileLen / SPARSE_BLOCK_SIZE;
        if (totalBlocksL > Integer.MAX_VALUE) return -1L;
        int totalBlocks = (int) totalBlocksL;

        FileInputStream in = null;
        BufferedOutputStream out = null;
        java.io.RandomAccessFile raf = null;
        try {
            in = new FileInputStream(rawFile);
            out = new BufferedOutputStream(new FileOutputStream(sparseFile), IO_BUFFER_SIZE);

            ByteBuffer hdr = ByteBuffer.allocate(SPARSE_FILE_HDR_SZ).order(ByteOrder.LITTLE_ENDIAN);
            hdr.putInt(SPARSE_HEADER_MAGIC);
            hdr.putShort(SPARSE_MAJOR_VERSION);
            hdr.putShort(SPARSE_MINOR_VERSION);
            hdr.putShort(SPARSE_FILE_HDR_SZ);
            hdr.putShort(SPARSE_CHUNK_HDR_SZ);
            hdr.putInt(SPARSE_BLOCK_SIZE);
            hdr.putInt(totalBlocks);
            hdr.putInt(0);
            hdr.putInt(0);
            out.write(hdr.array());

            byte[] readBuf = new byte[IO_BUFFER_SIZE];
            LongBuffer longs = ByteBuffer.wrap(readBuf).asLongBuffer();
            byte[] runBuf = new byte[RAW_RUN_MAX_BLOCKS * SPARSE_BLOCK_SIZE];
            int runBlocks = 0;
            int zeroRun = 0;
            int chunks = 0;
            int blocksDone = 0;
            final int longsPerBlock = SPARSE_BLOCK_SIZE / 8;

            while (blocksDone < totalBlocks) {
                int want = Math.min(readBuf.length, (totalBlocks - blocksDone) * SPARSE_BLOCK_SIZE);
                readFully(in, readBuf, want);
                int n = want / SPARSE_BLOCK_SIZE;
                for (int i = 0; i < n; i++) {
                    int base = i * longsPerBlock;
                    boolean zero = true;
                    for (int j = 0; j < longsPerBlock; j++) {
                        if (longs.get(base + j) != 0L) { zero = false; break; }
                    }
                    if (zero) {
                        if (runBlocks > 0) {
                            writeRawChunk(out, runBuf, runBlocks);
                            chunks++;
                            runBlocks = 0;
                        }
                        zeroRun++;
                    } else {
                        if (zeroRun > 0) {
                            writeDontCareChunk(out, zeroRun);
                            chunks++;
                            zeroRun = 0;
                        }
                        System.arraycopy(readBuf, i * SPARSE_BLOCK_SIZE, runBuf, runBlocks * SPARSE_BLOCK_SIZE, SPARSE_BLOCK_SIZE);
                        runBlocks++;
                        if (runBlocks == RAW_RUN_MAX_BLOCKS) {
                            writeRawChunk(out, runBuf, runBlocks);
                            chunks++;
                            runBlocks = 0;
                        }
                    }
                }
                blocksDone += n;
                addProgress(want, label);
                checkCancel();
                if (stopWorkers) throw new IOException("تم إيقاف المعالجة.");
            }
            if (runBlocks > 0) { writeRawChunk(out, runBuf, runBlocks); chunks++; }
            if (zeroRun > 0) { writeDontCareChunk(out, zeroRun); chunks++; }

            out.flush();
            out.close();
            out = null;

            raf = new java.io.RandomAccessFile(sparseFile, "rw");
            raf.seek(20);
            ByteBuffer cnt = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);
            cnt.putInt(chunks);
            raf.write(cnt.array());
            raf.close();
            raf = null;
            return sparseFile.length();
        } finally {
            if (in != null) try { in.close(); } catch (IOException ignored) {}
            if (out != null) try { out.close(); } catch (IOException ignored) {}
            if (raf != null) try { raf.close(); } catch (IOException ignored) {}
        }
    }

    private void writeDontCareChunk(OutputStream out, int blocks) throws IOException {
        ByteBuffer h = ByteBuffer.allocate(SPARSE_CHUNK_HDR_SZ).order(ByteOrder.LITTLE_ENDIAN);
        h.putShort(CHUNK_TYPE_DONT_CARE);
        h.putShort((short) 0);
        h.putInt(blocks);
        h.putInt(SPARSE_CHUNK_HDR_SZ);
        out.write(h.array());
    }

    private void writeRawChunk(OutputStream out, byte[] data, int blocks) throws IOException {
        int payload = blocks * SPARSE_BLOCK_SIZE;
        ByteBuffer h = ByteBuffer.allocate(SPARSE_CHUNK_HDR_SZ).order(ByteOrder.LITTLE_ENDIAN);
        h.putShort(CHUNK_TYPE_RAW);
        h.putShort((short) 0);
        h.putInt(blocks);
        h.putInt(SPARSE_CHUNK_HDR_SZ + payload);
        out.write(h.array());
        out.write(data, 0, payload);
    }

    private static void readFully(InputStream in, byte[] buf, int len) throws IOException {
        int off = 0;
        while (off < len) {
            int r = in.read(buf, off, len - off);
            if (r < 0) throw new IOException("نهاية غير متوقعة للملف أثناء القراءة.");
            off += r;
        }
    }

    private static boolean isAlreadySparseImage(File file) {
        FileInputStream fis = null;
        try {
            fis = new FileInputStream(file);
            byte[] m = new byte[4];
            if (fis.read(m) == 4) {
                return ByteBuffer.wrap(m).order(ByteOrder.LITTLE_ENDIAN).getInt() == SPARSE_HEADER_MAGIC;
            }
        } catch (Exception ignored) {
        } finally {
            if (fis != null) try { fis.close(); } catch (IOException ignored) {}
        }
        return false;
    }

    // ==================== 7z ====================
    private class SevenZSink implements Sink {
        private final SevenZOutputFile out;
        private final byte[] buf = new byte[IO_BUFFER_SIZE];

        SevenZSink(File f, int modeIdx, int preset) throws IOException {
            out = new SevenZOutputFile(f);
            if (modeIdx == 3) {
                out.setContentMethods(Collections.singletonList(new SevenZMethodConfiguration(SevenZMethod.COPY)));
            } else {
                out.setContentMethods(Collections.singletonList(
                        new SevenZMethodConfiguration(SevenZMethod.LZMA2, new LZMA2Options(preset))));
            }
        }

        @Override
        public void add(Ready r, int index, int total) throws IOException {
            String label = "ضغط 7z (" + index + "/" + total + "): " + r.path;
            listener.onLog(label + " (" + formatBytes(r.size) + ")");
            SevenZArchiveEntry e = out.createArchiveEntry(r.file, r.path);
            out.putArchiveEntry(e);
            FileInputStream in = new FileInputStream(r.file);
            try {
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                    addProgress(n, label);
                    checkCancel();
                }
            } finally {
                in.close();
            }
            out.closeArchiveEntry();
        }

        @Override
        public void finish() throws IOException {
            out.finish();
        }

        @Override
        public void close() {
            try { out.close(); } catch (IOException ignored) {}
        }
    }

    // ==================== TAR / TAR.XZ ====================
    private class TarSink implements Sink {
        private final TarArchiveOutputStream tar;
        private final byte[] buf = new byte[IO_BUFFER_SIZE];

        TarSink(File f, boolean xz, int preset) throws IOException {
            OutputStream base = new BufferedOutputStream(new FileOutputStream(f), IO_BUFFER_SIZE);
            OutputStream chain = xz ? new XZCompressorOutputStream(base, preset) : base;
            tar = new TarArchiveOutputStream(chain);
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
            tar.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX);
        }

        @Override
        public void add(Ready r, int index, int total) throws IOException {
            String label = "ضغط TAR (" + index + "/" + total + "): " + r.path;
            listener.onLog(label);
            TarArchiveEntry e = new TarArchiveEntry(r.file, r.path);
            tar.putArchiveEntry(e);
            FileInputStream in = new FileInputStream(r.file);
            try {
                int n;
                while ((n = in.read(buf)) != -1) {
                    tar.write(buf, 0, n);
                    addProgress(n, label);
                    checkCancel();
                }
            } finally {
                in.close();
            }
            tar.closeArchiveEntry();
        }

        @Override
        public void finish() throws IOException {
            tar.finish();
        }

        @Override
        public void close() {
            try { tar.close(); } catch (IOException ignored) {}
        }
    }

    // ==================== ZIP ====================
    private class ZipSink implements Sink {
        private final ZipOutputStream zos;
        private final byte[] buf = new byte[IO_BUFFER_SIZE];

        ZipSink(File f, int level) throws IOException {
            zos = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(f), IO_BUFFER_SIZE));
            zos.setMethod(ZipOutputStream.DEFLATED);
            zos.setLevel(level);
        }

        @Override
        public void add(Ready r, int index, int total) throws IOException {
            String label = "ضغط ZIP (" + index + "/" + total + "): " + r.path;
            listener.onLog(label);
            zos.putNextEntry(new ZipEntry(r.path));
            FileInputStream in = new FileInputStream(r.file);
            try {
                int n;
                while ((n = in.read(buf)) != -1) {
                    zos.write(buf, 0, n);
                    addProgress(n, label);
                    checkCancel();
                }
            } finally {
                in.close();
            }
            zos.closeEntry();
        }

        @Override
        public void finish() throws IOException {
            zos.finish();
            zos.flush();
        }

        @Override
        public void close() {
            try { zos.close(); } catch (IOException ignored) {}
        }
    }

    // ==================== أدوات مساعدة ====================
    private static void collectFilesRecursive(File dir, List<File> out) {
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File c : children) {
            if (c.isDirectory()) collectFilesRecursive(c, out);
            else if (c.isFile()) out.add(c);
        }
    }

    private static String getRelativePath(File baseDir, File file) {
        String b = baseDir.getAbsolutePath();
        String f = file.getAbsolutePath();
        if (f.startsWith(b)) {
            String rel = f.substring(b.length());
            if (rel.startsWith("/")) rel = rel.substring(1);
            return rel;
        }
        return file.getName();
    }

    public static long folderSize(File dir) {
        long size = 0;
        File[] files = dir.listFiles();
        if (files == null) return 0;
        for (File f : files) {
            if (f.isDirectory()) size += folderSize(f);
            else size += f.length();
        }
        return size;
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] c = f.listFiles();
            if (c != null) for (File x : c) deleteRecursive(x);
        }
        f.delete();
    }

    public static String formatBytes(long bytes) {
        if (bytes <= 0) return "0 بايت";
        final String[] units = new String[]{"بايت", "كيلوبايت", "ميجابايت", "جيجابايت"};
        int g = (int) (Math.log10(bytes) / Math.log10(1024));
        if (g >= units.length) g = units.length - 1;
        return new DecimalFormat("#,##0.##").format(bytes / Math.pow(1024, g)) + " " + units[g];
    }

    public static String formatDurationArabic(long millis) {
        long totalSec = millis / 1000L;
        long h = totalSec / 3600L;
        long m = (totalSec % 3600L) / 60L;
        long s = totalSec % 60L;
        if (h > 0) return String.format(Locale.US, "%d س و %02d د و %02d ث", h, m, s);
        if (m > 0) return String.format(Locale.US, "%d د و %02d ث", m, s);
        return s + " ثانية";
    }
}
