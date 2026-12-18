package com.oshare.airdrop.receive;

import com.oshare.airdrop.L10n;

import com.oshare.airdrop.hook.HansGuard;
import com.oshare.airdrop.Log;
import com.oshare.airdrop.Native;
import com.oshare.airdrop.Report;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;

import com.oshare.airdrop.live.LivePhoto;
import com.oshare.airdrop.live.MotionPhoto;
import com.oshare.airdrop.net.Su;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 把收到的文件放进公共目录：照片与视频进 {@code DCIM/AirDrop}，其余进
 * {@code Download/AirDrop}；{@code receive.directory} 填了目录则全部进那一个。
 *
 * <p># 为什么不能直接写文件
 *
 * <p>这个应用是 {@code targetSdk 37}，从 Android 11 起，公共目录就不再是「路径」而是
 * 「媒体库里的行」：{@code File} 往 {@code /sdcard/Pictures} 里写会被 FUSE 直接拒掉。
 * 唯一的路是 {@link ContentResolver#insert} —— 先插一行，拿到内容 Uri，再往里写字节。
 * 实测过四个目标路径（{@code Pictures/}、{@code Movies/}、{@code Documents/}、
 * {@code Download/}）都收，而绝对路径 {@code /sdcard/Pictures/OPAirDrop} 会被改写成
 * {@code (invalid)/sdcard/...}，所以这里只传相对路径。
 *
 * <p># 为什么要过一次暂存
 *
 * <p>库（{@link Native}）按路径写文件，而且它的价值有一半在那些路径规则上：先写
 * {@code .name.partial} 再原子改名、成员名不许逃出接收目录、一个成员写完才开下一个。
 * 把这些换成「往一个 fd 里写」需要库侧再开一套接口，而收益只是省一次同分区的顺序拷贝。
 * 所以库仍旧写到应用自己的目录（那里不需要任何权限），写完再由这里搬到公共目录。
 *
 * <p># 为什么先挂着 IS_PENDING
 *
 * <p>插入之后、字节写完之前，那一行在媒体库里是半成品：相册会去缩略图它，文件管理器
 * 会让人打开一个长度不对的文件。{@code IS_PENDING = 1} 把它们藏起来，整份拷完并核对过
 * 字节数才置 0，也就是「要么看不见，要么就是完整的一份」。
 *
 * <p># 重名不让这一份消失
 *
 * <p>插入时把名字交给媒体库去重是不够的。它自己会在重名时试 {@code name (1).ext} 到
 * {@code name (32).ext}，全占满就抛 {@code Failed to build unique file}；更要紧的是它
 * 的「这个名字空着吗」是一次查询，而门口现在同时站着好几条连接（见 {@code Listener}
 * 的类注释）——两条连接对同一个名字各查一次，都得到「空着」，然后一起去建同一个文件。
 * 2026-11-21 的日志正是这个形状：四条失败落在 {@code 26.080} 到 {@code 26.156} 的
 * 七十六毫秒里，而单份 5.7 MB 的串行拷贝要几百毫秒，它们只能是并发撞的。
 *
 * <p>所以这里自己负责这件事：撞上了就换一个号再插（见 {@link #numbered}）。序号从 1
 * 顺次试，不是从计数器取，因为需要的是「最小可用名」，不是「下一个没用过的数」——
 * 目录里的 {@code (1)} 可能早就被上一轮占了。
 *
 * <p># 失败怎么算
 *
 * <p>一个文件存不下不牵连别的：这一批里成功的留在公共目录，失败的记在 {@link Result}
 * 里，由调用方说给用户听。整批回滚（legacy 的 mosey 版就是那么做的）在「收到五个、
 * 存下三个」的时候会连那三个一起删掉，而那三个已经是这人手里的东西了。
 */
public final class Publish {

    private static final String TAG = "OPAirDrop";

    /**
     * 落在公共目录下的那层文件夹名。
     *
     * <p>2026-11-16 从 {@code OPAirDrop} 改成 {@code AirDrop}，同时把落点收成两处：照片与视频进
     * {@code DCIM/AirDrop}（相册默认就扫这里，收完能在相册里直接看见），其余一切进
     * {@code Download/AirDrop}（那是唯一一个什么都收的地方）。
     */
    private static final String FOLDER = "AirDrop";

    /** 一次传输一个暂存目录，收完就删。 */
    private static final String STAGING = "_staging";

    /**
     * 给暂存目录的名字加的不重号。
     *
     * <p>光靠时间戳不够了：门口现在同时站着好几条连接（见 {@code Listener} 的类注释），
     * 而两条在同一个毫秒里要目录是完全可能的。那种情况下 {@code mkdirs()} 第二次会返回
     * false——第二条连接于是死在一句「暂存目录建不出来」上，而那句话对谁都不成立。
     *
     * <p>进程内计数器就够：这台设备上只有一个应用进程会建暂存目录，而重启之后计数器从 1
     * 重新开始，时间戳却已经换了一个。
     */
    private static final AtomicLong STAGES = new AtomicLong();

    private static final int BUFFER = 512 * 1024;

    /**
     * 同分区零拷贝落盘：不限制文件大小，所有接收文件（含实况合成图）均在单次 {@code su}
     * 批量调用中完成同卷原子 {@code mv}，避免多文件重复起进程与磁盘拷贝。
     */
    private static final long FAST_MOVE_TIMEOUT_MS = 8_000L;
    private static final String EMULATED_PRIMARY_PREFIX = "/storage/emulated/0/";
    private static final String LOWER_MEDIA_PRIMARY_PREFIX = "/data/media/0/";

    private Publish() {}

    /**
     * 这一次接收的暂存目录。
     *
     * <p>建在应用自己的外部目录里：那里不需要权限，和公共目录同一个分区，而且它本来
     * 就是这个应用唯一一直写的地方。每次一个时间戳子目录，上一轮万一没清干净，也不会和
     * 这一轮的文件名撞上。时间戳后面再跟一个进程内序号：同一个毫秒里两条连接都要目录时，
     * 只有时间戳的名字是一样的（见 {@link #STAGES}）。
     */
    public static File stage(Context context) throws IOException {
        File base = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        File root = new File(base != null ? base : context.getFilesDir(), STAGING);
        File directory = new File(root, Long.toString(System.currentTimeMillis(), 36)
                + "-" + STAGES.incrementAndGet());
        if (!directory.mkdirs()) {
            throw new IOException(L10n.fmt("暂存目录建不出来：%s", "無法建立暫存目錄：%s", "Could not create staging directory: %s", "一時フォルダを作成できません：%s", "임시 폴더를 만들 수 없음: %s", directory));
        }
        return directory;
    }

    /** 删掉一棵暂存树。发布成功后调用；失败时也调用，半截文件不该留着占地方。 */
    public static void discard(File directory) {
        if (directory == null) {
            return;
        }
        File[] children = directory.listFiles();
        if (children != null) {
            for (File child : children) {
                discard(child);
            }
        }
        if (!directory.delete()) {
            Log.w(TAG, "staged file left behind: " + directory);
        }
    }

    /**
     * 页面上「接收目录」那一行，留空时显示的就是这个。
     *
     * <p>写成一类一句而不是把目录并排列出来：那一行只有 13.5sp，两条
     * {@code Xxx/AirDrop} 连起来已经是一堵墙，而人真正要认的是「照片进相册」这件事。
     */
    public static String describe() {
        return L10n.fmt(
                "照片和视频进 %s/%s，其余进 %s/%s",
                "照片與影片存至 %s/%s，其餘存至 %s/%s",
                "Photos & videos to %s/%s; others to %s/%s",
                "写真・動画は %s/%s、その他は %s/%s",
                "사진·동영상은 %s/%s, 기타는 %s/%s",
                Bucket.PHOTO.root, FOLDER, Bucket.OTHER.root, FOLDER);
    }

    /**
     * 把暂存目录里的一份份文件搬到公共目录。
     *
     * @param configured {@code receive.directory} 的值；非空则全部进那一个目录，不再按类型分
     * @param overwrite  同名同目录的行先删掉，让新的一份顶上去。媒体库自己遇到重名会改名成
     *                   {@code name (1).ext}，那是它替人做的决定，不是这个开关的意思
     * @return 每一份最终落在哪儿，以及哪些没存下
     * @throws IOException 一份都没存下时抛出第一个原因；存下了一部分则不抛
     */
    /**
     * 落盘发布：把暂存目录里的文件搬进公共目录并插入媒体库。
     *
     * <p>2026-11-27：**这一段必须串行**。传输本身可以并行（每条连接写自己的暂存目录），
     * 但「搬进公共目录 + 媒体库 IS_PENDING 提交 + 同名去重」共用同一批系统状态，两条并发
     * 时真机实测两份都没进相册。所以只锁发布这一段，传输不再排队——这正是方案 B 需要的形态。
     */
    public static synchronized Result run(Context context, Report report, File staged, String configured, boolean overwrite)
            throws IOException {
        String fixed = configured == null ? "" : configured.trim();
        List<Entry> entries = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        String reason = "";
        long landed = 0;
        // 同一个名字在一次 offer 里出现多遍是常见形状：对端把一张照片加进选择两次、或者
        // 在「转换后再发」的流程里把原图和转换结果列在一起（见 2026-11-21 那条 10 项、
        // 只有 2 个唯一名的 offer）。库里按名字落盘，所以那 5 个同名成员写到的是暂存区里
        // 的同一个文件——搬第 2 遍开始就是同一份字节的重复拷贝，而每一次都要在公共目录里
        // 再抢一次同一个名字，撞车的次数随重复数平方上涨。
        //
        // 这里按名字收一次。丢掉的不是内容：那些成员本来就是同一份。
        java.util.Set<String> seen = new java.util.LinkedHashSet<>();

        // 实况照片识别与合成（iPhone 侧为同 stem 的图 + .MOV + metadata.plist）：
        // 通过 LivePhoto.fuse() 合成为 ColorOS 17 相册与微信双兼容的宽 ftyp Motion Photo，
        // 并在入库时写入 o_is_live_photo=1 与 o_video_* 扩展列；仅合成成功时跳过配对视频与
        // plist，失败则自动退回图与视频分别落库，确保内容不丢（详见 docs/LIVE-PHOTO.md）。
        java.util.Map<String, String> livePairs = MotionPhoto.pairs(report.names());
        java.util.Set<String> merged = new java.util.HashSet<>();
        for (String name : report.names()) {
            if (MotionPhoto.isPlistMarker(name) || MotionPhoto.isAppleDouble(name)) {
                merged.add(name);
            }
        }
        if (livePairs.isEmpty()) {
            Log.d(TAG, "实况配对扫描：共 " + report.names().size() + " 项，无配对");
        } else {
            Log.i(TAG, "实况照片 " + livePairs.size() + " 组（共 " + report.names().size()
                    + " 项）：pairs=" + livePairs + "，尝试合成为动态照片");
        }
        // 合成结果（图名 -> Motion）：先于发布循环执行，仅合成成功时才把配对视频加入 merged；
        // 避免归档里 MOV 排在 JPG 之前时，合成失败却已跳过 MOV 导致视频丢失。
        java.util.Map<String, MotionPhoto.Motion> liveMotion = new java.util.HashMap<>();
        for (java.util.Map.Entry<String, String> pair : livePairs.entrySet()) {
            String videoName = pair.getKey();
            String imageName = pair.getValue();
            File imageFile = new File(staged, imageName);
            File videoFile = new File(staged, videoName);
            if (!imageFile.isFile() || !videoFile.isFile()) {
                continue;
            }
            try {
                liveMotion.put(imageName, LivePhoto.fuse(imageFile, videoFile));
                merged.add(videoName);
            } catch (IOException | RuntimeException failure) {
                Log.w(TAG, "Motion Photo 合成失败，图与视频分别落库：" + failure);
            }
        }

        ContentResolver resolver = context.getContentResolver();
        List<PendingItem> pending = new ArrayList<>();
        long publishStartNs = System.nanoTime();

        // 阶段 1：筛选待发布文件，在 MediaStore 建立 IS_PENDING=1 占位行并解析底层 /data/media/0 路径。
        // 非覆盖模式（!overwrite）且批量 ≥4 份时使用 4 线程并发建占位行：IS_PENDING=1 落盘名为带毫秒戳的
        // `.pending-<ts>-<name>`，互不冲突，可把 50 文件准备耗时由 ~640ms 压至 ~200ms。
        List<PrepareSpec> specs = new ArrayList<>();
        java.util.Map<String, Integer> prepareDupCounts = new java.util.HashMap<>();
        for (String name : report.names()) {
            if (!seen.add(name)) {
                continue;
            }
            // Live Photo 包的标记文件（metadata.plist）或已成功合入主图的配对视频：不单独落库。
            if (merged.contains(name)) {
                continue;
            }
            File source = new File(staged, name);
            // 成员的另一种形态是目录（cpio 里的 TYPE_DIRECTORY），它没有字节可搬；而
            // 「名字在报告里、文件却不在」只可能是库里中途放弃了这个成员，两种情况都不该
            // 在公共目录里留下一份空文件。
            if (!source.isFile()) {
                continue;
            }
            // 实况照片的 Oplus 扩展列：相册的实况判定读 MediaStore 行的 o_is_live_photo
            // 与 o_video_*（2026-11-26 实测：文件 XMP 对齐后相册仍不认，列才是开关）。
            // 这几列在条目插入时一起给（owner 写自己的行），事后补写会被拒。
            ContentValues extra = null;
            MotionPhoto.Motion motion = liveMotion.get(name);
            if (motion != null) {
                extra = new ContentValues();
                extra.put("o_is_live_photo", 1);
                extra.put("o_video_size", motion.data.length);
                extra.put("o_video_duration", motion.durationMs);
                extra.put("o_video_width", motion.width);
                extra.put("o_video_height", motion.height);
            }
            Bucket bucket = fixed.isEmpty() ? Bucket.of(name) : null;
            String directory = bucket == null ? fixed : bucket.root + "/" + FOLDER;
            String fileName = source.getName();
            String mime = mimeOf(fileName);
            Uri collection = bucket == null
                    ? MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)
                    : bucket.collection;
            String key = targetNameKey(directory, fileName);
            int dupIdx = prepareDupCounts.getOrDefault(key, 0);
            prepareDupCounts.put(key, dupIdx + 1);
            // 并发 insert(IS_PENDING=1) 时 Android MediaProvider 以秒级时间戳拼
            // `.pending-<sec>-<DISPLAY_NAME>`，多线程同秒插入同名文件会撞车导致返回重复 URI 或
            // 提交期 SecurityException；为同批第 2 份起分配唯一临时占位名，commit 时再改回原名。
            boolean renamedInPrepare = dupIdx > 0 && !overwrite;
            String insertName = renamedInPrepare ? ("op" + dupIdx + "_" + fileName) : fileName;
            specs.add(new PrepareSpec(name, source, fileName, insertName, renamedInPrepare,
                    mime, directory, collection, extra));
        }

        boolean parallelPrepare = specs.size() >= 4 && !overwrite;
        ExecutorService pool = null;
        try {
            if (parallelPrepare) {
                pool = Executors.newFixedThreadPool(Math.min(4, specs.size()));
                List<Future<PrepareOutcome>> futures = new ArrayList<>(specs.size());
                for (PrepareSpec spec : specs) {
                    futures.add(pool.submit(() -> prepareOne(resolver, spec, false)));
                }
                for (Future<PrepareOutcome> f : futures) {
                    PrepareOutcome outcome;
                    try {
                        outcome = f.get();
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new IOException("publish prepare interrupted", ie);
                    } catch (ExecutionException ee) {
                        Throwable cause = ee.getCause();
                        Log.w(TAG, "could not prepare item: " + cause);
                        if (reason.isEmpty()) {
                            reason = cause == null ? ee.toString() : cause.toString();
                        }
                        continue;
                    }
                    if (outcome.item != null) {
                        pending.add(outcome.item);
                    } else {
                        Log.w(TAG, "could not publish " + outcome.specName + ": " + outcome.failure);
                        skipped.add(outcome.fileName);
                        if (reason.isEmpty() && outcome.failure != null) {
                            reason = outcome.failure.getMessage() == null
                                    ? outcome.failure.toString() : outcome.failure.getMessage();
                        }
                    }
                }
            } else {
                for (PrepareSpec spec : specs) {
                    PrepareOutcome outcome = prepareOne(resolver, spec, overwrite);
                    if (outcome.item != null) {
                        pending.add(outcome.item);
                    } else {
                        Log.w(TAG, "could not publish " + outcome.specName + ": " + outcome.failure);
                        skipped.add(outcome.fileName);
                        if (reason.isEmpty() && outcome.failure != null) {
                            reason = outcome.failure.getMessage() == null
                                    ? outcome.failure.toString() : outcome.failure.getMessage();
                        }
                    }
                }
            }

            long afterPrepareNs = System.nanoTime();

            // 阶段 2：按目标目录分组，单次（或按 64 份分片）su 批量同卷零拷贝原子 mv（每组仅 1 次 stat/chown/chmod/chcon）。
            tryBatchFastMove(pending);
            long afterMoveNs = System.nanoTime();

            // 阶段 3：仅对极少数未命中零拷贝的条目回退流式写入，统一提交 IS_PENDING=0 入库。
            // 按 (directory, lowercase name) 分组：
            // 1) 不同名条目全部在 4 线程池并发提交；
            // 2) 同名组先由调用线程顺序提交以保留系统原生 (1)..(32) 命名；一旦触发 MediaProvider
            //    32 个同名上限（hitUniqueLimit），同组剩余条目立即可免探测直接赋唯一兜底名并
            //    扇出到 4 线程池并发提交（无嵌套 f.get()，杜绝死锁）。
            if (pending.size() >= 4) {
                if (pool == null) {
                    pool = Executors.newFixedThreadPool(Math.min(4, pending.size()));
                }
                java.util.LinkedHashMap<String, List<PendingItem>> byTarget = groupByTargetKey(pending);
                List<Future<CommitOutcome>> futures = new ArrayList<>(pending.size());
                List<List<PendingItem>> dupGroups = new ArrayList<>();
                for (List<PendingItem> group : byTarget.values()) {
                    if (group.size() == 1) {
                        PendingItem single = group.get(0);
                        futures.add(pool.submit(() -> commitSafely(resolver, single, false, 0)));
                    } else {
                        dupGroups.add(group);
                    }
                }
                int saltSeq = 1;
                for (List<PendingItem> group : dupGroups) {
                    boolean saturated = false;
                    for (int i = 0; i < group.size(); i++) {
                        PendingItem item = group.get(i);
                        if (saturated) {
                            int salt = saltSeq++;
                            futures.add(pool.submit(() -> commitSafely(resolver, item, true, salt)));
                            continue;
                        }
                        CommitOutcome outcome = commitSafely(resolver, item, false, saltSeq++);
                        if (outcome.entry != null) {
                            entries.add(outcome.entry);
                            landed += outcome.entry.size;
                        } else {
                            Log.w(TAG, "could not publish " + outcome.failedName + ": " + outcome.failure);
                            skipped.add(outcome.failedName);
                            if (reason.isEmpty() && outcome.failure != null) {
                                reason = outcome.failure.getMessage() == null
                                        ? outcome.failure.toString() : outcome.failure.getMessage();
                            }
                        }
                        if (item.hitUniqueLimit) {
                            saturated = true;
                        }
                    }
                }
                for (Future<CommitOutcome> f : futures) {
                    CommitOutcome outcome;
                    try {
                        outcome = f.get();
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new IOException("publish interrupted", ie);
                    } catch (ExecutionException ee) {
                        Throwable cause = ee.getCause();
                        Log.w(TAG, "could not publish item: " + cause);
                        if (reason.isEmpty()) {
                            reason = cause == null ? ee.toString() : cause.toString();
                        }
                        continue;
                    }
                    if (outcome.entry != null) {
                        entries.add(outcome.entry);
                        landed += outcome.entry.size;
                    } else {
                        Log.w(TAG, "could not publish " + outcome.failedName + ": " + outcome.failure);
                        skipped.add(outcome.failedName);
                        if (reason.isEmpty() && outcome.failure != null) {
                            reason = outcome.failure.getMessage() == null
                                    ? outcome.failure.toString() : outcome.failure.getMessage();
                        }
                    }
                }
            } else {
                for (PendingItem item : pending) {
                    try {
                        Entry entry = commitPending(resolver, item, false, 0);
                        entries.add(entry);
                        landed += entry.size;
                    } catch (IOException | RuntimeException failure) {
                        Log.w(TAG, "could not publish " + item.name + ": " + failure);
                        skipped.add(item.name);
                        if (reason.isEmpty()) {
                            reason = failure.getMessage() == null ? failure.toString() : failure.getMessage();
                        }
                    }
                }
            }
            long afterCommitNs = System.nanoTime();
            if (pending.size() > 1) {
                Log.i(TAG, "批量落盘耗时：" + entries.size() + "/" + pending.size()
                        + " 份 (prepare=" + ((afterPrepareNs - publishStartNs) / 1_000_000L)
                        + "ms, move=" + ((afterMoveNs - afterPrepareNs) / 1_000_000L)
                        + "ms, commit=" + ((afterCommitNs - afterMoveNs) / 1_000_000L)
                        + "ms, total=" + ((afterCommitNs - publishStartNs) / 1_000_000L) + "ms)");
            }
        } finally {
            if (pool != null) {
                pool.shutdownNow();
            }
        }
        if (entries.isEmpty() && !reason.isEmpty()) {
            throw new IOException(reason);
        }
        // 一次接收结束就把 hans 放行规则异步补一遍：不阻塞 Publish 锁与完成卡发布。
        com.oshare.airdrop.AppExecutors.io().execute(() -> HansGuard.ensure("接收完成"));
        // 报的是真正落到公共目录的字节数，不是收到的：有文件没存下时，这两个数不一样，
        // 而通知上那句话说的是「存到」，不该把没存下的算进去。
        return new Result(entries, landed, skipped, reason);
    }

    private static final class PrepareSpec {
        final String name;
        final File source;
        final String fileName;
        final String insertName;
        final boolean renamedInPrepare;
        final String mime;
        final String directory;
        final Uri collection;
        final ContentValues extra;

        PrepareSpec(String name, File source, String fileName, String insertName,
                    boolean renamedInPrepare, String mime, String directory,
                    Uri collection, ContentValues extra) {
            this.name = name;
            this.source = source;
            this.fileName = fileName;
            this.insertName = insertName;
            this.renamedInPrepare = renamedInPrepare;
            this.mime = mime;
            this.directory = directory;
            this.collection = collection;
            this.extra = extra;
        }
    }

    private static final class PrepareOutcome {
        final PendingItem item;
        final String specName;
        final String fileName;
        final Throwable failure;

        private PrepareOutcome(PendingItem item, String specName, String fileName, Throwable failure) {
            this.item = item;
            this.specName = specName;
            this.fileName = fileName;
            this.failure = failure;
        }

        static PrepareOutcome ok(PendingItem item) {
            return new PrepareOutcome(item, null, null, null);
        }

        static PrepareOutcome fail(String specName, String fileName, Throwable failure) {
            return new PrepareOutcome(null, specName, fileName, failure);
        }
    }

    private static PrepareOutcome prepareOne(ContentResolver resolver, PrepareSpec spec, boolean overwrite) {
        Uri uri = null;
        try {
            if (overwrite) {
                replace(resolver, spec.collection, spec.fileName, spec.directory);
            }
            uri = insert(resolver, spec.collection, spec.insertName, spec.mime, spec.directory, spec.extra);
            long expectedSize = spec.source.length();
            String lowerSrc = toLowerMediaPath(spec.source.getAbsolutePath());
            String lowerDst = null;
            if (lowerSrc != null) {
                // 确保 MediaProvider 已在底层文件系统创建出 .pending-... 占位文件及其属主/SELinux 上下文。
                try (OutputStream touch = resolver.openOutputStream(uri, "w")) {
                    if (touch != null) {
                        String pendingPath = queryDataPath(resolver, uri);
                        String mappedDst = toLowerMediaPath(pendingPath);
                        if (mappedDst != null && !mappedDst.equals(lowerSrc)) {
                            lowerDst = mappedDst;
                        }
                    }
                } catch (IOException | RuntimeException ignored) {
                    // 无法触达底层占位路径时，阶段 3 自动回退到流式写入。
                }
            }
            return PrepareOutcome.ok(new PendingItem(
                    spec.source, spec.fileName, spec.directory, uri, expectedSize,
                    lowerSrc, lowerDst, spec.renamedInPrepare));
        } catch (IOException | RuntimeException failure) {
            if (uri != null) {
                try {
                    resolver.delete(uri, null, null);
                } catch (RuntimeException ignored) {
                }
            }
            return PrepareOutcome.fail(spec.name, spec.fileName, failure);
        }
    }

    private static final class PendingItem {
        final File source;
        final String name;
        final String directory;
        final Uri uri;
        final long expectedSize;
        final String lowerSrc;
        final String lowerDst;
        final boolean renamedInPrepare;
        boolean fastMoved;
        volatile boolean hitUniqueLimit;

        PendingItem(File source, String name, String directory, Uri uri,
                    long expectedSize, String lowerSrc, String lowerDst, boolean renamedInPrepare) {
            this.source = source;
            this.name = name;
            this.directory = directory;
            this.uri = uri;
            this.expectedSize = expectedSize;
            this.lowerSrc = lowerSrc;
            this.lowerDst = lowerDst;
            this.renamedInPrepare = renamedInPrepare;
        }
    }

    private static CommitOutcome commitSafely(ContentResolver resolver, PendingItem item,
                                              boolean preferUniqueName, int salt) {
        try {
            return CommitOutcome.ok(commitPending(resolver, item, preferUniqueName, salt));
        } catch (IOException | RuntimeException failure) {
            return CommitOutcome.fail(item.name, failure);
        }
    }

    /** 为触及 MediaProvider 32 次同名上限的文件构造不撞车的唯一兜底文件名。 */
    static String buildUniqueFallbackName(String name, long nowMs, int salt) {
        int dot = name.lastIndexOf('.');
        String stem = dot < 0 || dot == name.length() - 1 ? name : name.substring(0, dot);
        String suffix = dot < 0 || dot == name.length() - 1 ? "" : name.substring(dot);
        if (salt > 0) {
            return stem + "_" + (nowMs % 100_000_000L) + "_" + salt + suffix;
        }
        return stem + "_" + (nowMs % 100_000_000L) + suffix;
    }

    static String targetNameKey(String directory, String name) {
        return (directory == null ? "" : directory) + "\0"
                + (name == null ? "" : name.toLowerCase(Locale.ROOT));
    }

    private static java.util.LinkedHashMap<String, List<PendingItem>> groupByTargetKey(List<PendingItem> pending) {
        java.util.LinkedHashMap<String, List<PendingItem>> groups = new java.util.LinkedHashMap<>();
        for (PendingItem item : pending) {
            String key = targetNameKey(item.directory, item.name);
            List<PendingItem> bucket = groups.get(key);
            if (bucket == null) {
                bucket = new ArrayList<>();
                groups.put(key, bucket);
            }
            bucket.add(item);
        }
        return groups;
    }

    /**
     * 提交单份已建立 {@code IS_PENDING=1} 的文件：若阶段 2 已零拷贝就位则直接置 {@code IS_PENDING=0}，
     * 否则回退到流式拷贝；任一步骤失败均删除当前占位行，不影响同批其它文件。
     */
    private static Entry commitPending(ContentResolver resolver, PendingItem item,
                                       boolean preferUniqueName, int salt) throws IOException {
        long copied = 0;
        try {
            if (item.fastMoved) {
                copied = item.expectedSize;
            } else {
                try (InputStream in = new FileInputStream(item.source);
                     OutputStream out = resolver.openOutputStream(item.uri, "w")) {
                    if (out == null) {
                        throw new IOException(L10n.fmt("「%s」不给写", "無法寫入「%s」", "Cannot write to %s", "「%s」に書き込めません", "'%s'에 쓸 수 없습니다", item.directory));
                    }
                    byte[] buffer = new byte[BUFFER];
                    for (int count; (count = in.read(buffer)) != -1; ) {
                        out.write(buffer, 0, count);
                        copied += count;
                    }
                }
                if (copied != item.expectedSize) {
                    throw new IOException(L10n.fmt("写进去的字节数和收到的对不上：%s", "寫入位元組數與接收不符：%s", "Written size does not match received size: %s", "書き込みサイズが一致しません：%s", "기록된 크기가 수신 크기와 일치하지 않음: %s", item.name));
                }
            }
            ContentValues committed = new ContentValues();
            committed.put(MediaStore.MediaColumns.IS_PENDING, 0);
            if (preferUniqueName) {
                committed.put(MediaStore.MediaColumns.DISPLAY_NAME,
                        buildUniqueFallbackName(item.name, System.currentTimeMillis(), salt));
            } else if (item.renamedInPrepare) {
                committed.put(MediaStore.MediaColumns.DISPLAY_NAME, item.name);
            }
            try {
                if (resolver.update(item.uri, committed, null, null) != 1) {
                    throw new IOException(L10n.fmt("保存「%s」失败", "儲存「%s」失敗", "Failed to save %s", "「%s」の保存に失敗しました", "'%s' 저장 실패", item.name));
                }
            } catch (IllegalStateException taken) {
                // Android 14–17 的 MediaProvider 在 insert(IS_PENDING=1) 阶段只建临时
                // `.pending-<ts>-<name>`（必然唯一，不会触发重名上限），真正校验 32 次同名
                // 上限并抛 `Failed to build unique file` 发生在 IS_PENDING 置 0 改名提交时。
                // 原地换带短时间戳的 DISPLAY_NAME 重试，无需重拷文件。
                String message = taken.getMessage();
                if (message == null || !message.contains("unique file")) {
                    throw taken;
                }
                item.hitUniqueLimit = true;
                long now = System.currentTimeMillis();
                int dot = item.name.lastIndexOf('.');
                String stem = dot < 0 || dot == item.name.length() - 1 ? item.name : item.name.substring(0, dot);
                String suffix = dot < 0 || dot == item.name.length() - 1 ? "" : item.name.substring(dot);
                String[] fallbacks = new String[]{
                        buildUniqueFallbackName(item.name, now, salt),
                        stem + "_" + now + "_" + (System.nanoTime() & 0xffffL) + suffix
                };
                boolean updated = false;
                IllegalStateException last = taken;
                for (String alt : fallbacks) {
                    ContentValues retry = new ContentValues();
                    retry.put(MediaStore.MediaColumns.IS_PENDING, 0);
                    retry.put(MediaStore.MediaColumns.DISPLAY_NAME, alt);
                    try {
                        if (resolver.update(item.uri, retry, null, null) == 1) {
                            updated = true;
                            break;
                        }
                    } catch (IllegalStateException again) {
                        last = again;
                    }
                }
                if (!updated) {
                    throw new IOException(L10n.fmt("保存「%s」失败（同名兜底改名被拒）", "儲存「%s」失敗（同名改名遭拒）", "Failed to save %s (rename fallback rejected)", "「%s」の保存に失敗しました（同名リネーム拒否）", "'%s' 저장 실패(이름 변경 거부됨)", item.name), last);
                }
            }
        } catch (IOException | RuntimeException failure) {
            try {
                resolver.delete(item.uri, null, null);
            } catch (RuntimeException ignored) {
                // 删不掉也不能盖住真正的原因，那一行本来就还挂着 IS_PENDING，媒体库看不见它。
            }
            throw failure;
        }

        // 系统可能改过名字（重名时加 (1)），也可能把路径挪回规范的位置。报告里的必须是
        // 文件真正叫什么，而不是我们请求的名字——否则通知上那句话立刻就是假的。
        String finalName = item.name;
        String finalDirectory = item.directory;
        try (Cursor row = resolver.query(item.uri,
                new String[]{MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH},
                null, null, null)) {
            if (row != null && row.moveToFirst()) {
                if (!row.isNull(0)) {
                    finalName = row.getString(0);
                }
                if (!row.isNull(1)) {
                    finalDirectory = row.getString(1);
                }
            }
        }
        return new Entry(finalName, strip(finalDirectory), copied, item.uri);
    }

    private static final class CommitOutcome {
        final Entry entry;
        final String failedName;
        final Throwable failure;

        private CommitOutcome(Entry entry, String failedName, Throwable failure) {
            this.entry = entry;
            this.failedName = failedName;
            this.failure = failure;
        }

        static CommitOutcome ok(Entry entry) {
            return new CommitOutcome(entry, null, null);
        }

        static CommitOutcome fail(String name, Throwable failure) {
            return new CommitOutcome(null, name, failure);
        }
    }

    /** 每次 su 批处理的最大文件数，避免超长命令行触发 ARG_MAX。 */
    private static final int FAST_MOVE_BATCH_SIZE = 64;

    /**
     * 生成单个同目录批次的零拷贝 {@code mv} shell 脚本：
     * 仅对首个有效目标占位文件执行 1 次 {@code stat -c '%u:%g %a %C'} 获取属主/权限/SELinux 上下文，
     * 逐文件仅 1 次原子 {@code mv -f}（同卷 rename 不会改写大小），末尾整批 1 次 {@code chown/chmod/chcon}，
     * 将 50 个文件的进程 fork 数从 450 次压降至 54 次（耗时 ~3.3s → ~0.25s）。
     */
    static String buildBatchFastMoveScript(List<String> srcs, List<String> dsts, List<Integer> indices) {
        int count = srcs.size();
        StringBuilder cmd = new StringBuilder(count * 180 + 256);
        cmd.append("ug=''; mode=''; ctx=''\n");
        cmd.append("set --\n");
        for (int k = 0; k < count; k++) {
            String qSrc = shellQuote(srcs.get(k));
            String qDst = shellQuote(dsts.get(k));
            int idx = indices.get(k);
            cmd.append("if [ -f ").append(qSrc).append(" ] && [ -f ").append(qDst).append(" ]; then\n");
            cmd.append("  if [ -z \"$ug\" ]; then\n");
            cmd.append("    meta=$(stat -c '%u:%g %a %C' ").append(qDst).append(" 2>/dev/null)\n");
            cmd.append("    ug=\"${meta%% *}\"; rest=\"${meta#* }\"; mode=\"${rest%% *}\"; ctx=\"${rest#* }\"\n");
            cmd.append("    [ \"$ctx\" = \"$mode\" ] || [ \"$ctx\" = \"?\" ] && ctx=''\n");
            cmd.append("  fi\n");
            cmd.append("  if [ -n \"$ug\" ] && [ -n \"$mode\" ] && mv -f ").append(qSrc).append(' ').append(qDst).append("; then\n");
            cmd.append("    set -- \"$@\" ").append(qDst).append('\n');
            cmd.append("    echo \"FM_OK ").append(idx).append("\"\n");
            cmd.append("  else echo \"FM_FAIL ").append(idx).append(" 13\"; fi\n");
            cmd.append("else echo \"FM_FAIL ").append(idx).append(" 12\"; fi\n");
        }
        cmd.append("if [ $# -gt 0 ]; then\n");
        cmd.append("  chown \"$ug\" \"$@\" 2>/dev/null\n");
        cmd.append("  chmod \"$mode\" \"$@\" 2>/dev/null\n");
        cmd.append("  [ -n \"$ctx\" ] && chcon \"$ctx\" \"$@\" 2>/dev/null\n");
        cmd.append("fi\n");
        return cmd.toString();
    }

    /**
     * 全量同卷零拷贝落盘快路径（不限文件大小、含实况合成图）：
     * 暂存目录与公共目录都在 {@code /data/media/0/} 同一文件系统上。按目标目录分组后在单次
     * {@code su} 脚本中批量原子 {@code mv} 并一次性还原属主/权限/SELinux 标签；单条失败仅影响该条，
     * 由调用方回退流式写入。
     */
    private static void tryBatchFastMove(List<PendingItem> pending) {
        List<PendingItem> candidates = new ArrayList<>();
        for (PendingItem item : pending) {
            if (item.lowerSrc != null && item.lowerDst != null) {
                candidates.add(item);
            }
        }
        if (candidates.isEmpty()) {
            return;
        }
        long startedAt = System.nanoTime();
        int movedCount = 0;
        long movedBytes = 0;
        // 按目标父目录分组，保证同组所有 .pending-* 占位文件共享相同属主、权限与 SELinux 上下文。
        Map<String, List<Integer>> groups = new LinkedHashMap<>();
        for (int i = 0; i < candidates.size(); i++) {
            String dst = candidates.get(i).lowerDst;
            int slash = dst.lastIndexOf('/');
            String parent = slash > 0 ? dst.substring(0, slash) : "";
            List<Integer> list = groups.get(parent);
            if (list == null) {
                list = new ArrayList<>();
                groups.put(parent, list);
            }
            list.add(i);
        }
        for (List<Integer> groupIndices : groups.values()) {
            for (int start = 0; start < groupIndices.size(); start += FAST_MOVE_BATCH_SIZE) {
                int end = Math.min(start + FAST_MOVE_BATCH_SIZE, groupIndices.size());
                List<String> srcs = new ArrayList<>(end - start);
                List<String> dsts = new ArrayList<>(end - start);
                List<Integer> batchIndices = new ArrayList<>(end - start);
                for (int k = start; k < end; k++) {
                    int idx = groupIndices.get(k);
                    PendingItem item = candidates.get(idx);
                    srcs.add(item.lowerSrc);
                    dsts.add(item.lowerDst);
                    batchIndices.add(idx);
                }
                String script = buildBatchFastMoveScript(srcs, dsts, batchIndices);
                long timeoutMs = Math.max(FAST_MOVE_TIMEOUT_MS, (end - start) * 300L);
                Su.Result result = Su.sh(script, timeoutMs);
                if (!result.started || result.timedOut) {
                    Log.w(TAG, "零拷贝批量落盘回退流式拷贝：started=" + result.started
                            + " timedOut=" + result.timedOut + " exit=" + result.exit + " " + result.firstLine());
                    continue;
                }
                for (String line : result.output.split("\n")) {
                    String trimmed = line.trim();
                    if (trimmed.startsWith("FM_OK ")) {
                        try {
                            int idx = Integer.parseInt(trimmed.substring(6).trim());
                            if (idx >= 0 && idx < candidates.size() && !candidates.get(idx).fastMoved) {
                                PendingItem ok = candidates.get(idx);
                                ok.fastMoved = true;
                                movedCount++;
                                movedBytes += ok.expectedSize;
                            }
                        } catch (NumberFormatException ignored) {
                        }
                    } else if (trimmed.startsWith("FM_FAIL ")) {
                        Log.w(TAG, "零拷贝单项回退流式拷贝：" + trimmed);
                    }
                }
            }
        }
        long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L;
        if (movedCount > 0) {
            Log.i(TAG, "零拷贝批量落盘成功：" + movedCount + "/" + candidates.size()
                    + " 份 (" + movedBytes + " B, " + elapsedMs + " ms)");
        }
    }

    @SuppressWarnings("deprecation")
    private static String queryDataPath(ContentResolver resolver, Uri uri) {
        try (Cursor row = resolver.query(uri, new String[]{MediaStore.MediaColumns.DATA}, null, null, null)) {
            if (row != null && row.moveToFirst() && !row.isNull(0)) {
                return row.getString(0);
            }
        } catch (RuntimeException ignored) {
            // 某些设备/场景查不到 _data 时直接回退流式拷贝。
        }
        return null;
    }

    /** 把主用户外部存储路径映射到同卷底层路径 {@code /data/media/0/...}；非法或跨卷返回 null。 */
    static String toLowerMediaPath(String emulatedPath) {
        if (emulatedPath == null || !emulatedPath.startsWith(EMULATED_PRIMARY_PREFIX)) {
            return null;
        }
        if (emulatedPath.indexOf('\0') >= 0 || emulatedPath.indexOf('\n') >= 0 || emulatedPath.indexOf('\r') >= 0) {
            return null;
        }
        String rel = emulatedPath.substring(EMULATED_PRIMARY_PREFIX.length());
        if (rel.isEmpty() || rel.contains("/../") || rel.startsWith("../") || rel.endsWith("/..") || rel.equals("..")) {
            return null;
        }
        return LOWER_MEDIA_PRIMARY_PREFIX + rel;
    }

    /** POSIX 单引号转义，保证任意文件名（空格、中文、括号、$、引号等）传给 sh 零注入风险。 */
    static String shellQuote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    /**
     * 在公共目录里要一行，重名就让号。
     *
     * <p>媒体库给的名字只在插入那一刻核对一次，而我们门口同时站着好几条连接，所以
     * 「名字空着」这个答案随时可能过期。撞上了它抛 {@link IllegalStateException}
     * （消息是 {@code Failed to build unique file}），这里接住、改一个号、再要一次。
     *
     * <p>只接这一种失败。其它 {@code RuntimeException}——没有权限、卷卸了、列不存在——
     * 换成别的名字也一样过不去，重试只会把真正的原因埋到第三十二次之后。
     */
    private static Uri insert(ContentResolver resolver, Uri collection, String name, String mime,
                              String directory, ContentValues extra) throws IOException {
        RuntimeException refusal = null;
        ContentValues activeExtra = (extra == null || extra.size() == 0) ? null : new ContentValues(extra);
        for (String candidate : numbered(name)) {
            int maxDrop = activeExtra == null ? 0 : activeExtra.size() + 1;
            for (int attempt = 0; attempt <= maxDrop; attempt++) {
                ContentValues values = new ContentValues();
                values.put(MediaStore.MediaColumns.DISPLAY_NAME, candidate);
                values.put(MediaStore.MediaColumns.MIME_TYPE, mime);
                values.put(MediaStore.MediaColumns.RELATIVE_PATH, directory);
                values.put(MediaStore.MediaColumns.IS_PENDING, 1);
                if (activeExtra != null) {
                    values.putAll(activeExtra);
                }
                try {
                    Uri uri = resolver.insert(collection, values);
                    if (uri == null) {
                        // 不是「名字被占」的形态（那是抛异常），而是这一卷根本不给建行。
                        throw new IOException(L10n.fmt("无法在「%s」里创建文件", "無法在「%s」建立檔案", "Could not create file in %s", "「%s」にファイルを作成できません", "'%s'에 파일을 만들 수 없습니다", directory));
                    }
                    return uri;
                } catch (IllegalArgumentException badColumn) {
                    // 不同版本 ColorOS / 非 Oplus 系统的 MediaStore 扩展列不一致（例如旧版
                    // ColorOS 或其他 Android 机型没有 o_video_width/o_video_height）。
                    // 逐列剔除不支持的扩展列并保留该系统支持的列；无法定位列名时回退纯标准列，
                    // 避免已合成好的实况照片因厂商列缺失而整张落库失败。
                    if (activeExtra == null || activeExtra.size() == 0) {
                        throw badColumn;
                    }
                    String missing = invalidColumn(badColumn.getMessage());
                    if (missing != null && activeExtra.containsKey(missing)) {
                        activeExtra.remove(missing);
                        Log.i(TAG, "MediaStore 不支持扩展列 " + missing + "，已降级移除后重试");
                        if (activeExtra.size() == 0) {
                            activeExtra = null;
                        }
                    } else {
                        Log.i(TAG, "MediaStore 拒绝扩展列（" + badColumn.getMessage() + "），回退标准列重试");
                        activeExtra = null;
                    }
                } catch (IllegalStateException taken) {
                    String message = taken.getMessage();
                    if (message == null || !message.contains("unique file")) {
                        throw taken;
                    }
                    refusal = taken;
                    break;
                }
            }
        }
        throw new IOException(L10n.fmt(
                "「%s」在「%s」里连着三十二个名字都被占了",
                "「%s」在「%s」中連續 32 個檔名皆已被佔用",
                "32 duplicate filenames already exist for %s in %s",
                "「%s」の同名ファイルが「%s」内に 32 件存在します",
                "'%s'에 대해 '%s' 내 32개의 중복 파일 이름이 이미 존재합니다",
                name, directory),
                refusal);
    }

    /** 从 MediaProvider 抛出的 {@code Invalid column <name>} 里提取列名。 */
    static String invalidColumn(String message) {
        if (message == null) {
            return null;
        }
        String marker = "Invalid column ";
        int idx = message.indexOf(marker);
        if (idx < 0) {
            return null;
        }
        String tail = message.substring(idx + marker.length()).trim();
        if (tail.isEmpty()) {
            return null;
        }
        int end = 0;
        while (end < tail.length()) {
            char c = tail.charAt(end);
            if (Character.isLetterOrDigit(c) || c == '_') {
                end++;
            } else {
                break;
            }
        }
        return end > 0 ? tail.substring(0, end) : null;
    }

    /**
     * 一轮候选名：原名，然后 {@code name (1).ext} 到 {@code name (32).ext}。
     *
     * <p>三十二是媒体库自己的上限（它内部就是这个数），这里不比它少也不比它多：少一个
     * 就可能在它还能成的地方先失败，多一个则它一定先抛。
     *
     * <p>序号插在扩展名前面而不是末尾：{@code clip.mp4 (1)} 不是视频，相册按扩展名认
     * 类型，那样存下去就是一个打不开的条目。
     */
    private static Iterable<String> numbered(String name) {
        List<String> candidates = new ArrayList<>(36);
        candidates.add(name);
        int dot = name.lastIndexOf('.');
        String stem = dot < 0 || dot == name.length() - 1 ? name : name.substring(0, dot);
        String suffix = dot < 0 || dot == name.length() - 1 ? "" : name.substring(dot);
        for (int number = 1; number <= 32; number++) {
            candidates.add(stem + " (" + number + ")" + suffix);
        }
        // 超过 MediaStore 默认 32 次同名编号上限时，自动追加短时间戳兜底，避免重复接收同名文件失败。
        long now = System.currentTimeMillis();
        candidates.add(stem + "_" + (now % 100_000_000L) + suffix);
        candidates.add(stem + "_" + now + "_1" + suffix);
        candidates.add(stem + "_" + now + "_2" + suffix);
        return candidates;
    }

    /**
     * 打开覆盖时，先让位。
     *
     * <p>只删同一个目录下的同名行。这个开关本来就是「再发一次，用新的那份」，而媒体库的
     * 做法是留两份：{@code IMG_0001.jpg} 和 {@code IMG_0001 (1).jpg}，相册里并排出现。
     */
    private static void replace(ContentResolver resolver, Uri collection, String name, String directory) {
        try (Cursor row = resolver.query(collection, new String[]{MediaStore.MediaColumns._ID},
                MediaStore.MediaColumns.RELATIVE_PATH + "=? AND " + MediaStore.MediaColumns.DISPLAY_NAME + "=?",
                new String[]{strip(directory) + "/", name}, null)) {
            if (row == null) {
                return;
            }
            List<Long> ids = new ArrayList<>();
            while (row.moveToNext()) {
                ids.add(row.getLong(0));
            }
            for (long id : ids) {
                resolver.delete(Uri.withAppendedPath(collection, Long.toString(id)), null, null);
            }
        } catch (RuntimeException ignored) {
            // 删不掉就按不覆盖走：多一份比丢一份好，而这不是值得让整次接收失败的事。
        }
    }

    /** {@code RELATIVE_PATH} 是带尾斜杠的（{@code Pictures/OPAirDrop/}），话里不带。 */
    private static String strip(String path) {
        return path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
    }

    private static String extension(String name) {
        int dot = name.lastIndexOf('.');
        return dot < 0 || dot == name.length() - 1
                ? "" : name.substring(dot + 1).toLowerCase(Locale.US);
    }

    /**
     * 这个文件名进哪一类。
     *
     * <p>按扩展名分，不按 MIME：库给回来的是名字，对端也可能什么都不声明，而一个
     * {@code .mov} 是视频这件事在两边都成立。认不出来的进「其他」，也就是下载目录——
     * 那是唯一一个「什么都收」的地方。
     */
    private static String mimeOf(String name) {
        String type = TYPES.get(extension(name));
        return type == null ? "application/octet-stream" : type;
    }

    /**
     * 三类落点：照片、视频、其余。
     *
     * <p>前两类的公共目录根都是 {@code DCIM}——相册扫的是它，不是 {@code Pictures}。声音、文档、
     * 压缩包一律进 {@code Download}：把它们混进 DCIM 只会让相册里多出一堆打不开的条目。
     */
    private enum Bucket {
        PHOTO(Environment.DIRECTORY_DCIM, MediaStore.Images.Media.EXTERNAL_CONTENT_URI),
        VIDEO(Environment.DIRECTORY_DCIM, MediaStore.Video.Media.EXTERNAL_CONTENT_URI),
        OTHER(Environment.DIRECTORY_DOWNLOADS, MediaStore.Downloads.EXTERNAL_CONTENT_URI);

        public final String root;
        public final Uri collection;

        Bucket(String root, Uri collection) {
            this.root = root;
            this.collection = collection;
        }

        public static Bucket of(String name) {
            String extension = extension(name);
            if (PHOTOS.contains(extension)) {
                return PHOTO;
            }
            if (VIDEOS.contains(extension)) {
                return VIDEO;
            }
            return OTHER;
        }
    }

    private static final java.util.Set<String> PHOTOS = set(
            "jpg", "jpeg", "jpe", "png", "gif", "webp", "bmp", "heic", "heif", "avif",
            "dng", "tif", "tiff", "raw", "cr2", "nef", "arw", "orf", "rw2");

    private static final java.util.Set<String> VIDEOS = set(
            "mp4", "mov", "m4v", "mkv", "webm", "3gp", "3g2", "avi", "wmv", "flv",
            "mpg", "mpeg", "ts", "mts", "m2ts");

    /** 扩展名到 MIME。查不到的一律 {@code application/octet-stream}。 */
    private static final java.util.Map<String, String> TYPES = types();


    private static java.util.Set<String> set(String... values) {
        return java.util.Collections.unmodifiableSet(
                new java.util.LinkedHashSet<>(java.util.Arrays.asList(values)));
    }

    private static java.util.Map<String, String> types() {
        java.util.Map<String, String> map = new java.util.HashMap<>();
        String[][] rows = {
                // 图
                {"jpg", "image/jpeg"}, {"jpeg", "image/jpeg"}, {"jpe", "image/jpeg"},
                {"png", "image/png"}, {"gif", "image/gif"}, {"webp", "image/webp"},
                {"bmp", "image/bmp"}, {"heic", "image/heic"}, {"heif", "image/heif"},
                {"avif", "image/avif"}, {"dng", "image/x-adobe-dng"}, {"tif", "image/tiff"},
                {"tiff", "image/tiff"}, {"raw", "image/x-raw"},
                // 视频
                {"mp4", "video/mp4"}, {"mov", "video/quicktime"}, {"m4v", "video/x-m4v"},
                {"mkv", "video/x-matroska"}, {"webm", "video/webm"}, {"3gp", "video/3gpp"},
                {"3g2", "video/3gpp2"}, {"avi", "video/x-msvideo"}, {"wmv", "video/x-ms-wmv"},
                {"flv", "video/x-flv"}, {"mpg", "video/mpeg"}, {"mpeg", "video/mpeg"},
                {"ts", "video/mp2t"}, {"mts", "video/mp2t"}, {"m2ts", "video/mp2t"},
                // 音频
                {"mp3", "audio/mpeg"}, {"m4a", "audio/mp4"}, {"aac", "audio/aac"},
                {"wav", "audio/x-wav"}, {"flac", "audio/flac"}, {"ogg", "audio/ogg"},
                {"oga", "audio/ogg"}, {"opus", "audio/opus"}, {"amr", "audio/amr"},
                {"aiff", "audio/x-aiff"}, {"aif", "audio/x-aiff"}, {"wma", "audio/x-ms-wma"},
                // 文档
                {"txt", "text/plain"}, {"md", "text/markdown"}, {"csv", "text/csv"},
                {"pdf", "application/pdf"}, {"doc", "application/msword"},
                {"docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"},
                {"rtf", "application/rtf"}, {"odt", "application/vnd.oasis.opendocument.text"},
                {"xls", "application/vnd.ms-excel"},
                {"xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"},
                {"ods", "application/vnd.oasis.opendocument.spreadsheet"},
                {"ppt", "application/vnd.ms-powerpoint"},
                {"pptx", "application/vnd.openxmlformats-officedocument.presentationml.presentation"},
                {"odp", "application/vnd.oasis.opendocument.presentation"},
                {"epub", "application/epub+zip"},
                // 其他
                {"zip", "application/zip"}, {"rar", "application/vnd.rar"},
                {"7z", "application/x-7z-compressed"}, {"tar", "application/x-tar"},
                {"gz", "application/gzip"}, {"bz2", "application/x-bzip2"},
                {"xz", "application/x-xz"}, {"apk", "application/vnd.android.package-archive"},
                {"ipa", "application/octet-stream"}, {"iso", "application/x-iso9660-image"},
                {"dmg", "application/x-apple-diskimage"}, {"exe", "application/vnd.microsoft.portable-executable"},
                {"bin", "application/octet-stream"}, {"json", "application/json"},
                {"xml", "application/xml"}, {"html", "text/html"}, {"htm", "text/html"},
        };
        for (String[] row : rows) {
            map.put(row[0], row[1]);
        }
        return java.util.Collections.unmodifiableMap(map);
    }

    /** 一份文件在公共目录里的最终身份。 */
    public static final class Entry {
        public final String name;
        /** 相对公共根，例如 {@code Pictures/OPAirDrop}；不带尾斜杠。 */
        public final String directory;
        public final long size;

        /**
         * 媒体库给这一行的地址，{@code content://media/…}。
         *
         * <p>它存在的唯一理由是「打开文件」那个按钮。这个应用收完就把字节交给媒体库，
         * 自己手上不再有可共享的路径，而 {@code file://} 从 Android 7 起就不许穿过进程
         * 边界了——所以能指向这份文件、又能被别的应用读到的，只有这一串。
         *
         * <p>不留下来的代价过去已经出现过：按钮画得出、点下去什么也不发生，因为事件里
         * 每一份都没有 {@code uri}，而 {@code openFiles} 只认 {@code content} 开头的。
         */
        public final Uri uri;

        public Entry(String name, String directory, long size, Uri uri) {
            this.name = name;
            this.directory = directory;
            this.size = size;
            this.uri = uri;
        }
    }

    /** 一次发布的全部结果。 */
    public static final class Result {
        private final List<Entry> entries;
        private final long bytes;
        private final List<String> skipped;
        private final String reason;

        public Result(List<Entry> entries, long bytes, List<String> skipped, String reason) {
            this.entries = java.util.Collections.unmodifiableList(entries);
            this.bytes = bytes;
            this.skipped = java.util.Collections.unmodifiableList(skipped);
            this.reason = reason;
        }

        public List<Entry> entries() {
            return entries;
        }

        public long bytes() {
            return bytes;
        }

        public List<String> skipped() {
            return skipped;
        }

        public String reason() {
            return reason;
        }
    }
}
