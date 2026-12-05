package com.pab.companion;

import android.app.*;
import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import org.json.*;
import javax.net.ssl.HttpsURLConnection;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

public final class TransferService extends Service {
    static final String PHOTOS = "com.google.android.apps.photos";
    static final String DIRECTORY = "DCIM/Camera/";
    static final String LEGACY_DIRECTORY = "Movies/PixelAutoBackup/";
    private static final Uri VIDEOS = MediaStore.Video.Media.getContentUri("external_primary");
    private static final String COL_NAME = MediaStore.MediaColumns.DISPLAY_NAME;
    private static final String COL_PATH = MediaStore.MediaColumns.RELATIVE_PATH;
    private static final String COL_PENDING = MediaStore.MediaColumns.IS_PENDING;
    static volatile TransferService running;
    private static final String ACTION_STOP = "com.pab.companion.STOP";
    private final ScheduledExecutorService syncThread = Executors.newSingleThreadScheduledExecutor();
    private final ExecutorService ioThread = Executors.newSingleThreadExecutor();
    /** Batch verification queries MediaStore for every clip; keep it off the main and transfer threads. */
    private final ExecutorService checkThread = Executors.newSingleThreadExecutor();
    private final AtomicBoolean busy = new AtomicBoolean();
    private final AtomicBoolean changed = new AtomicBoolean(true);
    private volatile Link link;
    private volatile Work work;
    private volatile String message = "PC 연결 대기 중";
    private volatile String network = "";
    private volatile String current = "";
    private volatile long bytes;
    private volatile long accountUntil;
    private volatile String confirmedAccount = "";
    private volatile Work lastWork;
    private volatile boolean pcRunning;
    private volatile long lastConnected;
    private boolean syncRetry;
    private volatile JSONObject totals = new JSONObject();
    private long autoInspectAt;
    private static final long AUTO_RETRY_MS = TimeUnit.MINUTES.toMillis(3);
    private volatile String inspectionHint = "";
    private String notificationText = "";
    private long last;
    private volatile int interval = 15;
    private SharedPreferences prefs;

    static final class Clip {
        final String id, name;
        final long size;
        Clip(JSONObject node) throws JSONException {
            id = node.getString("id");
            name = node.getString("name");
            size = node.getLong("size");
            if (!id.matches("[a-f0-9]{64}") || name.contains("/") || name.contains("\\")
                    || size <= 0 || size > 10_000_000_000L) throw new JSONException("영상 정보 오류");
        }
    }
    static final class Work {
        final int batch;
        final boolean cleanup;
        final long reserve;
        final String account, namespace, scope;
        final List<Clip> clips = new ArrayList<>();
        Work(JSONObject response, Link link) throws JSONException {
            JSONObject active = response.getJSONObject("active");
            batch = active.getInt("id");
            cleanup = active.getBoolean("cleanup");
            reserve = Math.max(0, response.getLong("reserve"));
            account = response.getString("account");
            namespace = link.namespace;
            String job = response.optString("job", "");
            if (!job.matches("[a-f0-9]{0,32}")) throw new JSONException("작업 정보 오류");
            // Records are filed per PC job, so a job file reset on the PC never reuses this phone's old records.
            scope = job.isEmpty() ? namespace : namespace + "-" + job;
            JSONArray files = response.getJSONArray("videos");
            for (int i = 0; i < files.length(); i++) clips.add(new Clip(files.getJSONObject(i)));
        }
        String key(Clip clip) { return scope + "-" + batch + "-" + clip.id; }
        /** The record key used before PC job IDs (0.3.2 and earlier). */
        String legacyKey(Clip clip) { return namespace + "-" + batch + "-" + clip.id; }
        boolean sameBatch(Work other) { return other != null && other.batch == batch && other.scope.equals(scope); }
    }
    private static final String[] RECORD_SUFFIXES = {".stage", ".uri", ".path", ".publishedAt", ".deletedAt", ".deleteAuthorized"};
    private int failures;
    private long lastDiscovery;

    @Override public void onCreate() {
        super.onCreate();
        prefs = getSharedPreferences("job", MODE_PRIVATE);
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel("transfer", "백업 진행", NotificationManager.IMPORTANCE_LOW));
        running = this;
        syncThread.scheduleWithFixedDelay(this::checkIn, 1, 1, TimeUnit.SECONDS);
    }
    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopFromNotification();
            return START_NOT_STICKY;
        }
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pending = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE);
        startForeground(125, new Notification.Builder(this, "transfer")
                .setContentTitle("오토픽셀").setContentText("PC와 백업 상태 동기화 중")
                .setSmallIcon(android.R.drawable.stat_sys_upload).setContentIntent(pending)
                .addAction(stopAction()).build());
        try {
            if (!PhotosInspector.ready()) {
                stopSelf();
                return START_NOT_STICKY;
            }
            String token = Pairing.device(prefs);
            Link next = new Link(prefs.getString("pair", ""), token);
            if (link != null && !link.namespace.equals(next.namespace)) {
                confirmedAccount = "";
                work = null;
                lastWork = null;
                lastConnected = 0;
                totals = new JSONObject();
                pcRunning = false;
            }
            link = next;
            changed.set(true);
        } catch (Exception error) {
            setMessage(safeMessage(error));
            link = null;
        }
        return START_NOT_STICKY;
    }
    /** The notification's stop button: like "연결 해제" in the app, it stays stopped (also after a reboot) until "다시 연결". */
    private Notification.Action stopAction() {
        Intent stop = new Intent(this, TransferService.class).setAction(ACTION_STOP);
        PendingIntent pending = PendingIntent.getService(this, 1, stop, PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Action.Builder(null, "연결 멈추기", pending).build();
    }
    private void stopFromNotification() {
        prefs.edit().putBoolean("stopped", true).apply();
        PhotosInspector inspector = PhotosInspector.active;
        if (inspector != null) inspector.pauseInspection();
        stopForeground(true);
        stopSelf();
    }
    @Override public IBinder onBind(Intent intent) { return null; }
    @Override public void onDestroy() {
        if (running == this) running = null;
        link = null;
        syncThread.shutdownNow();
        ioThread.shutdownNow();
        checkThread.shutdownNow();
        // A check-in that was already running may have just re-posted the progress notification.
        getSystemService(NotificationManager.class).cancel(125);
        super.onDestroy();
    }
    private static String safeMessage(Exception error) {
        String detail = error.getMessage();
        return detail == null ? error.getClass().getSimpleName() : detail;
    }
    static boolean unlocked(Context context) {
        return context.getSystemService(PowerManager.class).isInteractive()
                && !context.getSystemService(KeyguardManager.class).isKeyguardLocked();
    }
    boolean accountOK(Work w) {
        return w != null && !w.account.isEmpty() && confirmedAccount.equalsIgnoreCase(w.account)
                && SystemClock.elapsedRealtime() < accountUntil;
    }
    private long free() {
        File external = getExternalFilesDir(null);
        if (external == null) return 0;
        return new StatFs(external.getAbsolutePath()).getAvailableBytes();
    }
    private void setMessage(String next) {
        if (!message.equals(next)) {
            message = next;
            changed.set(true);
        }
    }
    void accessibilityChanged() { changed.set(true); }

    private String storagePath(Work w, Clip c) {
        String fallback = uri(w,c) == null ? DIRECTORY : LEGACY_DIRECTORY;
        String path = prefs.getString(w.key(c) + ".path",fallback);
        return DIRECTORY.equals(path) ? DIRECTORY : LEGACY_DIRECTORY;
    }

    static final class Received {
        final String name, path;
        final Uri uri;
        final int stage;
        Received(String name,String path,Uri uri,int stage) {
            this.name=name;
            this.path=path;
            this.uri=uri;
            this.stage=stage;
        }
    }

    List<Received> received() {
        Work w = work != null ? work : lastWork;
        List<Received> files = new ArrayList<>();
        if (w != null) for (Clip c : w.clips) {
            int stage=stage(w,c);
            if (stage>0) files.add(new Received(c.name,storagePath(w,c),uri(w,c),stage));
        }
        return files;
    }
    boolean waitingForAccount() {
        Work w=work;
        return w!=null && (w.cleanup || nextUnverified()!=null) && !readyToInspect();
    }
    void inspectionHint(String hint) {
        if (!inspectionHint.equals(hint)) {
            inspectionHint=hint;
            changed.set(true);
        }
    }
    private String currentNote() {
        if (!network.isEmpty()) return network;
        if (work != null && nextUnverified()!=null && current.isEmpty()
                && unlocked(this) && !inspectionHint.isEmpty()) return inspectionHint;
        return message;
    }

    String connectionText() {
        if (lastConnected==0) return "PC 연결 대기";
        if (SystemClock.elapsedRealtime()-lastConnected>4_000L*interval) return "PC 응답 지연";
        return "PC 연결됨";
    }

    static final class Summary {
        int copied, batchCount, verified, total, cleaned;
        long copiedBytes, batchBytes;
    }

    /** PC totals merged with what this phone has already recorded but not yet reported. */
    Summary summary() {
        JSONObject view=totals;
        Summary s=new Summary();
        s.total=view.optInt("totalCount");
        s.verified=view.optInt("verifiedCount");
        s.copiedBytes=view.optLong("batchReceived");
        s.batchBytes=view.optLong("batchBytes");
        s.batchCount=view.optInt("batchCount");
        s.copied=view.optInt("batchCopied");
        s.cleaned=view.optInt("cleanedCount");
        Work w=work;
        if (w!=null && w.batch==view.optInt("batchNumber")) {
            int localCopied=0, localVerified=0;
            long localBytes=0;
            for (Clip c:w.clips) {
                int state=stage(w,c);
                if (state>=1) {localCopied++; localBytes+=c.size;}
                else if(c.id.equals(current)) localBytes+=Math.min(c.size,bytes);
                if (state>=2) localVerified++;
            }
            s.copiedBytes=Math.max(s.copiedBytes,localBytes);
            s.copied=Math.max(s.copied,localCopied);
            s.verified+=Math.max(0,localVerified-view.optInt("batchVerified"));
        }
        s.verified=Math.min(s.total,s.verified);
        return s;
    }

    String counts() {
        Summary s=summary();
        String bundle=s.batchCount>0 ? String.format(java.util.Locale.KOREA,"이번 묶음 전송 %,d / %,d개 · %.2f / %.2f GB",
                s.copied,s.batchCount,s.copiedBytes/1e9,s.batchBytes/1e9) : "현재 묶음 없음";
        return bundle+"\n원본 백업 확인 "+s.verified+" / "+s.total+"개";
    }

    private void updateNotification() {
        if (running!=this) return;
        String value=counts();
        String note=currentNote();
        // Repost when the title or status line changes too, or a stale error stays on screen.
        String shown=connectionText()+"\n"+value+"\n"+note;
        if (shown.equals(notificationText)) return;
        notificationText=shown;
        Intent open=new Intent(this,MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent target=PendingIntent.getActivity(this,0,open,PendingIntent.FLAG_IMMUTABLE);
        getSystemService(NotificationManager.class).notify(125,new Notification.Builder(this,"transfer")
                .setContentTitle("오토픽셀 · "+connectionText())
                .setContentText(value.replace("\n"," · ")).setStyle(new Notification.BigTextStyle().bigText(value+"\n"+note))
                .setSmallIcon(android.R.drawable.stat_sys_upload).setContentIntent(target)
                .addAction(stopAction()).setOnlyAlertOnce(true).setOngoing(true).build());
    }

    String verificationDiagnostic() {
        JSONObject view=totals;
        int saved=0;
        Work w=work;
        if(w!=null)for(Clip clip:w.clips)if(stage(w,clip)>=2)saved++;
        if (w==null) return "PC 반영 · 확인 "+view.optInt("verifiedCount")+" / "+view.optInt("totalCount")+"개";
        return "이번 묶음 · 폰에 확인 저장 "+saved+" / "+w.clips.size()+"개 · PC 반영 "+view.optInt("batchVerified")+"개";
    }

    String status() { return currentNote(); }

    String lastChecked() {
        Link active=link;
        long stamp=active==null?0:prefs.getLong(active.namespace+".lastVerified",0);
        stamp=Math.max(stamp, totals.optLong("lastVerified")*1000);
        return stamp>0 ? "마지막 백업 확인 "+android.text.format.DateFormat.getTimeFormat(this).format(new Date(stamp)) : "백업 확인 대기";
    }
    boolean readyToInspect() { return accountOK(work); }
    String expectedAccount() { Work w = work; return w == null ? "" : w.account; }
    void confirmAccount(String account) {
        Work w = work;
        if (w != null && w.account.equalsIgnoreCase(account)) {
            boolean first = !accountOK(w);
            confirmedAccount = w.account;
            accountUntil = SystemClock.elapsedRealtime() + TimeUnit.MINUTES.toMillis(30);
            if (first) setMessage("구글 포토 백업 계정 확인");
            if (first) verifyFromLibrary();
        }
    }
    void clearAccountProof() {
        confirmedAccount = "";
        accountUntil = 0;
    }
    private int stage(Work w, Clip c) { return prefs.getInt(w.key(c) + ".stage", 0); }
    private void stage(Work w, Clip c, int value) throws IOException {
        SharedPreferences.Editor editor=prefs.edit().putInt(w.key(c) + ".stage", value);
        if (value==1) editor.putLong(w.key(c) + ".publishedAt",System.currentTimeMillis());
        if (value==2) editor.putLong(w.namespace+".lastVerified",System.currentTimeMillis());
        if (!editor.commit()) {
            throw new IOException("파일 진행 기록을 저장할 수 없습니다.");
        }
        changed.set(true);
    }
    private Uri uri(Work w, Clip c) {
        String value = prefs.getString(w.key(c) + ".uri", "");
        if (!value.matches("content://media/external_primary/video/media/[0-9]+")) return null;
        return Uri.parse(value);
    }
    Clip nextUnverified() { return nextUnverified(Collections.emptySet()); }
    /** The first copied but unverified clip whose name is not in {@code skip}. */
    Clip nextUnverified(Set<String> skip) {
        Work w = work;
        if (w != null) for (Clip c : w.clips) if (stage(w,c) == 1 && !skip.contains(c.name)) return c;
        return null;
    }
    Uri uriFor(Clip c) {
        Work w = work;
        return w == null || c == null ? null : uri(w,c);
    }

    /*
     * Batch verification from Photos' own status. Photos shows "백업 중" while it uploads and "백업 완료"
     * once everything on the phone is backed up. When it shows "백업 완료" well after the last copy of the
     * batch was published (so Photos has seen every copy), the batch's camera-folder copies count as
     * backed up to the expected account (checked on the backup settings screen). No video is opened.
     * Only copies in the legacy folder, which Photos may not back up by default, are checked one by one.
     */
    private static final long LIBRARY_SETTLE_MS = TimeUnit.MINUTES.toMillis(2);
    /** Wall-clock time Photos last showed its whole backup as complete, or 0. */
    private volatile long libraryCompleteAt;

    private long lastPublished(Work w) {
        long last = 0;
        for (Clip c : w.clips) if (stage(w,c) >= 1) last = Math.max(last, prefs.getLong(w.key(c) + ".publishedAt", 0));
        return last;
    }
    private boolean libraryCovers(Work w) {
        return libraryCompleteAt > lastPublished(w) + LIBRARY_SETTLE_MS;
    }
    private boolean copying(Work w) {
        for (Clip c : w.clips) if (stage(w,c) == 0) return true;
        return false;
    }

    /** Copies are waiting for Photos to report "백업 완료". */
    boolean waitingForLibrary() {
        Work w = work;
        if (w == null || libraryCovers(w)) return false;
        for (Clip c : w.clips) if (stage(w,c) == 1 && DIRECTORY.equals(storagePath(w,c))) return true;
        return false;
    }

    /** Photos showed its whole backup as complete (home screen or account menu). */
    void libraryComplete() {
        libraryCompleteAt = System.currentTimeMillis();
        verifyFromLibrary();
    }

    /** Marks the batch's camera-folder copies verified once Photos' "백업 완료" covers them. */
    private void verifyFromLibrary() {
        Work w = work;
        if (w == null || !accountOK(w) || copying(w) || !libraryCovers(w)) return;
        try {
            checkThread.execute(() -> {
                if (w != work || !accountOK(w)) return;
                SharedPreferences.Editor editor = prefs.edit();
                int count = 0;
                for (Clip c : w.clips) {
                    if (stage(w,c) != 1 || !DIRECTORY.equals(storagePath(w,c)) || !sameOwnedItem(w,c,uri(w,c),false)) continue;
                    editor.putInt(w.key(c) + ".stage", 2);
                    count++;
                }
                if (count == 0) return;
                editor.putLong(w.namespace + ".lastVerified", System.currentTimeMillis());
                if (!editor.commit()) {
                    setMessage("파일 진행 기록을 저장할 수 없습니다.");
                    return;
                }
                inspectionHint("");
                setMessage("구글 포토 백업 완료 확인 · " + count + "개");
                changed.set(true);
            });
        } catch (RejectedExecutionException stopped) {
            // The service is shutting down; the next start checks again.
        }
    }

    /** The next video to open in Photos: only copies in the legacy folder are checked one by one. */
    Clip nextToOpen(Set<String> skip) {
        Work w = work;
        if (w == null) return null;
        for (Clip c : w.clips) {
            if (stage(w,c) == 1 && !skip.contains(c.name) && !DIRECTORY.equals(storagePath(w,c))) return c;
        }
        return null;
    }

    /**
     * Opens Google Photos by itself when there is something to check: copied clips that are not verified
     * yet, or a batch waiting for cleanup that needs the backup account confirmed again. It waits until the
     * whole batch is copied, then looks every few minutes until Photos reports "백업 완료".
     */
    private void maybeInspect(Work w) {
        PhotosInspector inspector = PhotosInspector.active;
        if (inspector == null || inspector.inFlow() || !unlocked(this)) return;
        int pending = 0;
        boolean cleanupWaiting = false;
        for (Clip c : w.clips) {
            int state = stage(w,c);
            if (state == 1) pending++;
            if (w.cleanup && state == 2) cleanupWaiting = true;
        }
        if (pending == 0 && !(cleanupWaiting && !accountOK(w))) return;
        // Photos is still being handed copies: look at its status once the whole batch is on the phone.
        if (pending > 0 && copying(w)) return;
        long now = SystemClock.elapsedRealtime();
        if (autoInspectAt != 0 && now - autoInspectAt < AUTO_RETRY_MS) return;
        autoInspectAt = now;
        inspector.autoStart();
    }
    /**
     * Names of the copied clips still waiting for verification, as Photos shows them. Built once per screen
     * read: matching each label against every clip of a large batch kept the main thread busy.
     */
    Set<String> unverifiedNames() {
        Work w = work;
        Set<String> names = new HashSet<>();
        if (w != null) for (Clip c : w.clips) if (stage(w,c)==1) names.add(PhotosEvidence.clean(c.name));
        return names;
    }
    boolean verify(String name) {
        Work w = work;
        if (!accountOK(w) || !unlocked(this)) return false;
        for (Clip c : w.clips) {
            if (stage(w,c) != 1 || !PhotosEvidence.clean(c.name).equals(name)) continue;
            try {
                if (!sameOwnedItem(w,c,uri(w,c),false)) {
                    inspectionHint("포토 상태 확인 · 받은 영상의 기기 위치를 확인할 수 없습니다.");
                    return false;
                }
                stage(w,c,2);
                setMessage("원본 백업 확인 · " + c.name);
                verifyFromLibrary();
                return true;
            } catch (Exception error) {
                setMessage(safeMessage(error));
                return false;
            }
        }
        return false;
    }
    private JSONObject makeReport(Work w) throws JSONException {
        JSONObject report = new JSONObject();
        JSONObject receipts = new JSONObject();
        JSONObject deleted = new JSONObject();
        if (w != null) for (Clip c : w.clips) {
            int stage = stage(w,c);
            if (stage > 0) receipts.put(c.id,stage);
            long at = prefs.getLong(w.key(c)+".deletedAt",0);
            if (stage == 3 && at > 0) deleted.put(c.id,at/1000);
        }
        Intent battery = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        return report.put("version",3).put("accessible",PhotosInspector.ready())
                .put("batch",w==null?0:w.batch).put("files",receipts).put("deleted",deleted)
                .put("current",current).put("bytes",bytes).put("free",free())
                .put("locked",!unlocked(this)).put("charging",battery != null
                        && battery.getIntExtra(BatteryManager.EXTRA_PLUGGED,0) != 0)
                .put("message",currentNote());
    }
    private void checkIn() {
        Link activeLink = link;
        if (activeLink == null) return;
        long now = SystemClock.elapsedRealtime();
        boolean urgent=changed.getAndSet(false);
        int delay=syncRetry?2:(pcRunning?interval:Math.min(2,interval));
        if (now-last < delay*1000L && !urgent) return;
        last = now;
        if (!PhotosInspector.ready()) setMessage("접근성 꺼짐 · 픽셀에서 접근성 서비스를 켜 주세요.");
        try {
            Work previous = work;
            JSONObject response = activeLink.sync(makeReport(previous));
            if (activeLink != link) return;
            if (response.optInt("version")!=3) throw new IOException("윈도우 오토픽셀도 0.3으로 업데이트해 주세요.");
            interval = Math.max(5, Math.min(120,response.optInt("interval",15)));
            network = "";
            syncRetry=false;
            failures=0;
            lastConnected=SystemClock.elapsedRealtime();
            pcRunning=response.optBoolean("running");
            JSONObject view=response.optJSONObject("progress");
            if (view!=null) totals=view;
            if (response.isNull("active")) {
                work = null;
                if (!busy.get()) {
                    String reason=response.optString("message");
                    if (!PhotosInspector.ready()) setMessage("접근성 꺼짐 · 픽셀에서 접근성 서비스를 켜 주세요.");
                    else if (totals.optInt("totalCount")>0 && totals.optInt("verifiedCount")==totals.optInt("totalCount"))
                        setMessage("전체 백업 확인 완료");
                    else setMessage(reason.isEmpty() ? "PC에서 전송 시작을 기다리는 중" : reason);
                }
                return;
            }
            Work next = new Work(response,activeLink);
            if (!next.sameBatch(previous)) {
                inspectionHint="";
                current="";
                bytes=0;
                // Runs on the I/O thread ahead of any transfer, so records are in place before they are used.
                ioThread.execute(() -> tidyRecords(next));
            }
            work = next;
            lastWork=next;
            if (!PhotosInspector.ready()) return;
            maybeInspect(next);
            if (!busy.compareAndSet(false,true)) return;
            ioThread.execute(() -> process(activeLink,next));
        } catch (Exception error) {
            network = "PC 통신 대기 · " + safeMessage(error);
            syncRetry=true;
            failures++;
            relocate(activeLink);
        } finally {
            updateNotification();
        }
    }

    /** A Wi-Fi PC that stopped answering may have been given a new address: look for it on the network. */
    private void relocate(Link active) {
        long now = SystemClock.elapsedRealtime();
        if (active.usb() || failures < 3 || (lastDiscovery != 0 && now - lastDiscovery < 30_000)) return;
        lastDiscovery = now;
        String host = Link.discover(active.namespace, active.port());
        if (host == null || host.equals(active.host())) return;
        try {
            String code = active.code(host);
            Link moved = new Link(code, Pairing.device(prefs));
            String shown = active.port() == 47626 ? host : host + ":" + active.port();
            if (!prefs.edit().putString("pair", code).putString("wifiAddress", shown).commit()) return;
            if (link == active) {
                link = moved;
                network = "PC 새 주소 " + shown + " · 다시 연결 중";
                changed.set(true);
            }
        } catch (Exception error) {
            network = "PC 주소 변경 확인 실패 · " + safeMessage(error);
        }
    }

    /**
     * Moves this batch's records from the key format before PC job IDs, then drops the records of every
     * other batch from this PC. The PC only hands out a new batch once the last one is cleaned, so only
     * the current batch's records are ever needed; without this the preferences file grows with every
     * video and is rewritten whole on each commit.
     */
    private void tidyRecords(Work w) {
        try {
            Map<String, ?> all = prefs.getAll();
            SharedPreferences.Editor editor = prefs.edit();
            Set<String> keep = new HashSet<>();
            boolean edited = false;
            for (Clip c : w.clips) {
                String key = w.key(c), legacy = w.legacyKey(c);
                keep.add(key);
                if (key.equals(legacy) || all.containsKey(key + ".stage") || all.containsKey(key + ".uri")) continue;
                for (String suffix : RECORD_SUFFIXES) {
                    Object value = all.get(legacy + suffix);
                    if (value instanceof Integer) editor.putInt(key + suffix, (Integer) value);
                    else if (value instanceof Long) editor.putLong(key + suffix, (Long) value);
                    else if (value instanceof String) editor.putString(key + suffix, (String) value);
                    else if (value instanceof Boolean) editor.putBoolean(key + suffix, (Boolean) value);
                    else continue;
                    edited = true;
                }
            }
            String prefix = w.namespace + "-";
            for (String name : all.keySet()) {
                int dot = name.lastIndexOf('.');
                if (name.startsWith(prefix) && dot > 0 && !keep.contains(name.substring(0, dot))) {
                    editor.remove(name);
                    edited = true;
                }
            }
            if (edited && !editor.commit()) setMessage("파일 진행 기록을 정리할 수 없습니다.");
            if (edited) changed.set(true);
        } catch (RuntimeException error) {
            setMessage(safeMessage(error));
        }
    }
    private void process(Link activeLink, Work w) {
        try {
            if (!PhotosInspector.ready()) return;
            if (w.cleanup) {
                if (!accountOK(w)) {
                    setMessage("정리 전 대기 · 구글 포토의 백업 설정에서 계정을 다시 확인해 주세요.");
                    return;
                }
                for (Clip c : w.clips) {
                    if (activeLink != link || !PhotosInspector.ready() || Thread.currentThread().isInterrupted()) return;
                    if (stage(w,c) == 3) continue;
                    if (stage(w,c) != 2) throw new IOException("기기에 확인 기록이 없어 정리를 보류했습니다.");
                    remove(w,c);
                }
                setMessage("픽셀 복사본 정리 완료");
                return;
            }
            boolean allVerified = true;
            for (Clip c : w.clips) {
                if (activeLink != link || !PhotosInspector.ready() || Thread.currentThread().isInterrupted()) return;
                // The copy can vanish before it is verified (e.g. Photos "Free up space"); fetch it again.
                if (stage(w,c) == 1 && copyGone(uri(w,c))) forgetCopy(w,c);
                if (stage(w,c) < 1) {
                    if (!pcRunning) {
                        setMessage("PC에서 전송 시작을 기다리는 중");
                        return;
                    }
                    setMessage("전송 중 · " + c.name);
                    copy(activeLink,w,c);
                }
                allVerified &= stage(w,c) >= 2;
            }
            if (allVerified) setMessage("묶음 백업 확인 완료 · 정리 대기");
            else if (!unlocked(this)) setMessage("화면 잠금 · 잠금 해제 후 백업 확인");
            else if (!accountOK(w)) setMessage("구글 포토 열기 · 백업 계정 확인 대기");
            else setMessage("수신 완료 · 구글 포토 백업 완료 대기");
        } catch (Exception error) {
            setMessage(safeMessage(error));
        } finally {
            busy.set(false);
        }
    }
    /** True when MediaStore no longer has this app's copy at all. Errors count as "still there". */
    private boolean copyGone(Uri target) {
        if (target == null) return false;
        try (Cursor cursor = getContentResolver().query(MediaStore.setIncludePending(target),
                new String[]{COL_NAME},null,null,null)) {
            return cursor != null && !cursor.moveToFirst();
        } catch (RuntimeException error) {
            return false;
        }
    }
    private void forgetCopy(Work w, Clip c) throws IOException {
        if (!prefs.edit().remove(w.key(c)+".uri").remove(w.key(c)+".path").putInt(w.key(c)+".stage",0).commit()) {
            throw new IOException("파일 진행 기록을 저장할 수 없습니다.");
        }
        changed.set(true);
    }
    /** Removes this app's visible copy of a clip that turned out incomplete or different, so it is fetched again. */
    private void discardPublished(Work w, Clip c, Uri target) throws IOException {
        if (sameOwnedItem(w,c,target,false)) getContentResolver().delete(target,null,null);
        if (!copyGone(target)) throw new IOException("기기 복사본을 정리하지 못했습니다.");
        forgetCopy(w,c);
    }
    private boolean sameOwnedItem(Work w, Clip c, Uri target, boolean allowPending) {
        if (target == null || !target.equals(uri(w,c))) return false;
        try (Cursor cursor = getContentResolver().query(MediaStore.setIncludePending(target),
                new String[]{COL_NAME,COL_PATH,COL_PENDING},null,null,null)) {
            return cursor != null && cursor.moveToFirst() && c.name.equals(cursor.getString(0))
                    && storagePath(w,c).equals(cursor.getString(1)) && (allowPending || cursor.getInt(2) == 0);
        }
    }
    private Uri prepare(Work w, Clip c) throws IOException {
        Uri target = uri(w,c);
        if (target != null) {
            if (!sameOwnedItem(w,c,target,true)) throw new IOException("전송 기록의 영상 위치가 바뀌었습니다.");
            return target;
        }
        String path=storagePath(w,c);
        // Only this scoped-storage app’s own rows are visible without a media read permission, and the
        // name carries the clip ID, so a row found here is this app's earlier copy of this same clip
        // (for example from a batch dropped when the PC unpaired). Reuse it when it is complete, since
        // the hash check in copy() decides; otherwise remove it and start over.
        try (Cursor existing = getContentResolver().query(MediaStore.setIncludePending(VIDEOS),
                new String[]{MediaStore.MediaColumns._ID,COL_PENDING,MediaStore.MediaColumns.SIZE},
                COL_NAME + "=? AND " + COL_PATH + "=?",new String[]{c.name,path},null)) {
            if (existing != null && existing.moveToFirst()) {
                Uri found = ContentUris.withAppendedId(VIDEOS,existing.getLong(0));
                boolean pending = existing.getInt(1) == 1;
                long size = existing.getLong(2);
                if (existing.moveToNext()) throw new IOException("같은 이름의 기기 파일이 여러 개입니다.");
                if (pending || size == c.size) target = found;
                else if (getContentResolver().delete(found,null,null) != 1) {
                    throw new IOException("같은 이름의 기기 파일이 있어 전송을 보류했습니다.");
                }
            }
        }
        if (target == null) {
            ContentValues values = new ContentValues();
            values.put(COL_NAME,c.name);
            values.put(COL_PATH,path);
            String ext = c.name.substring(c.name.lastIndexOf('.')+1);
            String mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
            values.put(MediaStore.MediaColumns.MIME_TYPE,mime != null && mime.startsWith("video/") ? mime : "video/*");
            values.put(COL_PENDING,1);
            target = getContentResolver().insert(VIDEOS,values);
            if (target == null) throw new IOException("픽셀에서 영상 파일을 만들 수 없습니다.");
        }
        if (!prefs.edit().putString(w.key(c)+".uri",target.toString()).putString(w.key(c)+".path",path).commit()) {
            throw new IOException("기기 미디어 ID를 저장할 수 없습니다.");
        }
        if (!sameOwnedItem(w,c,target,true)) throw new IOException("픽셀 영상 이름 또는 폴더가 다릅니다.");
        return target;
    }
    private void copy(Link activeLink, Work w, Clip c) throws Exception {
        Uri target = prepare(w,c);
        // A reused copy that is already visible in the camera folder is only ever checked, never written.
        boolean published = sameOwnedItem(w,c,target,false);
        current = c.id;
        String hash;
        ParcelFileDescriptor pfd = getContentResolver().openFileDescriptor(target,"rw");
        if (pfd == null) throw new IOException("기기 파일을 열 수 없습니다.");
        try (FileOutputStream output = new ParcelFileDescriptor.AutoCloseOutputStream(pfd)) {
            FileChannel channel = output.getChannel();
            long offset = channel.size();
            if (published && offset != c.size) {
                output.close();
                discardPublished(w,c,target);
                throw new IOException("기기 복사본이 원본과 달라 다시 받습니다.");
            }
            if (offset > c.size) { channel.truncate(0); offset=0; }
            if (c.size - offset > free()-w.reserve) throw new IOException("픽셀 공간 부족 · 설정 또는 저장공간 확인");
            bytes=offset;
            changed.set(true);
            HttpsURLConnection connection = activeLink.connect("/v1/file/"+c.id);
            try {
                if (offset==c.size) connection.setRequestMethod("HEAD");
                else if (offset>0) connection.setRequestProperty("Range","bytes="+offset+"-");
                int status=connection.getResponseCode();
                if (status==503) throw new IOException("PC에서 원본 확인값 계산 중 · 잠시 후 이어서 받습니다.");
                if (status==409) throw new IOException("PC 원본 확인 실패 · "+Link.errorText(connection));
                hash=connection.getHeaderField("X-File-SHA256");
                if (hash==null || !hash.matches("[a-f0-9]{64}")) throw new IOException("원본을 읽을 수 없습니다 · PC 응답 "+status);
                if (offset<c.size) {
                    if (offset==0 && status!=200 || offset>0 && (status!=206 ||
                            !("bytes "+offset+"-"+(c.size-1)+"/"+c.size).equals(connection.getHeaderField("Content-Range")))){
                        throw new IOException("PC 전송 범위 응답 오류");
                    }
                    channel.position(offset);
                    try (InputStream input=connection.getInputStream()) {
                        byte[] buffer=new byte[256*1024];
                        int count;
                        while ((count=input.read(buffer))!=-1) {
                            if (activeLink!=link || !pcRunning || !PhotosInspector.ready() || Thread.currentThread().isInterrupted()) throw new InterruptedIOException("전송 일시 중지");
                            if (count>c.size-bytes) throw new IOException("전송 바이트가 원본 크기를 넘었습니다.");
                            ByteBuffer data=ByteBuffer.wrap(buffer,0,count);
                            while(data.hasRemaining())channel.write(data);
                            bytes+=count;
                        }
                    }
                    channel.force(true);
                } else if (status != 200) {
                    throw new IOException("원본 검증에 필요한 PC 응답을 받지 못했습니다.");
                }
            } finally { connection.disconnect(); }
        }
        if (bytes != c.size) throw new IOException("전송이 중단되었습니다. 다음 연결에서 이어받습니다.");
        MessageDigest digest=MessageDigest.getInstance("SHA-256");
        long length=0;
        try (InputStream input=getContentResolver().openInputStream(target)) {
            if (input==null) throw new IOException("픽셀 파일을 다시 읽을 수 없습니다.");
            byte[] buffer=new byte[256*1024];
            int count;
            while ((count=input.read(buffer))!=-1) {
                digest.update(buffer,0,count);
                length+=count;
            }
        }
        if (length!=c.size || !hash.equals(Link.hex(digest.digest()))) {
            if (published) {
                // Never leave a wrong copy where Photos backs it up.
                discardPublished(w,c,target);
                throw new IOException("해시 불일치 · 기기 복사본을 지우고 다시 받습니다.");
            }
            try (ParcelFileDescriptor file=getContentResolver().openFileDescriptor(target,"rwt")) {
                if (file==null) throw new IOException("해시 불일치 · 손상된 전송을 초기화할 수 없습니다.");
            }
            throw new IOException("해시 불일치 · 처음부터 다시 받습니다.");
        }
        ContentValues values = new ContentValues();
        values.put(COL_PENDING,0);
        if (!sameOwnedItem(w,c,target,false) &&
                (getContentResolver().update(target,values,null,null)!=1 || !sameOwnedItem(w,c,target,false))) {
            throw new IOException("영상 공개 상태를 확인할 수 없습니다.");
        }
        stage(w,c,1);
        current="";
        bytes=0;
    }
    private void remove(Work w, Clip c) throws IOException {
        Uri target=uri(w,c);
        if (target==null) throw new IOException("정리할 픽셀 파일 ID가 없습니다.");
        if (!copyGone(target)) {
            if (!sameOwnedItem(w,c,target,false)) {
                // Something else now sits under this ID or the copy was moved: never delete it.
                throw new IOException("정리 대상의 파일명 또는 위치가 달라 보류했습니다.");
            }
            if (!prefs.edit().putBoolean(w.key(c)+".deleteAuthorized",true).commit())
                throw new IOException("정리 시작 상태를 저장할 수 없습니다.");
            getContentResolver().delete(target,null,null);
        }
        // Report the cleanup only once the phone itself confirms the copy is gone: no row under the
        // recorded media ID and no copy of ours with the same name in the same folder.
        if (!copyGone(target) || ownCopyExists(w,c)) {
            throw new IOException("픽셀 복사본 삭제를 확인하지 못했어요. 잠시 후 다시 확인합니다.");
        }
        if (!prefs.edit().putLong(w.key(c)+".deletedAt",System.currentTimeMillis())
                .putInt(w.key(c)+".stage",3).commit()) {
            throw new IOException("파일 진행 기록을 저장할 수 없습니다.");
        }
        changed.set(true);
    }

    /** Whether this app still owns a video with the clip's name in its folder (pending rows included). */
    private boolean ownCopyExists(Work w, Clip c) {
        try (Cursor rows = getContentResolver().query(MediaStore.setIncludePending(VIDEOS),
                new String[]{MediaStore.MediaColumns._ID}, COL_NAME + "=? AND " + COL_PATH + "=?",
                new String[]{c.name,storagePath(w,c)},null)) {
            return rows == null || rows.moveToFirst();
        } catch (RuntimeException error) {
            return true;
        }
    }
}
