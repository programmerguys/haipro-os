package org.agentos.lab;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.ImageFormat;
import android.hardware.HardwareBuffer;
import android.hardware.SyncFence;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.view.Display;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONObject;

/** Owns a real independent Android display. The local socket exposes its actual frames and display-scoped input. */
public final class VirtualDisplayHost {
    private static final int SHELL_UID = 2000;
    private static final int SHELL_GID = 2000;
    static DisplaySlot slot;
    static File DIR;
    static String SOCKET;
    static final String generation=UUID.randomUUID().toString();
    static final int WIDTH=720,HEIGHT=1280,DENSITY=240;
    private static final Duration FRAME_FENCE_TIMEOUT = Duration.ofSeconds(1);
    static volatile byte[] jpeg=new byte[0];
    static volatile long frameAt;
    static volatile long frameElapsedMs,frameSequence;
    static volatile boolean running=true;
    static int displayId;
    private static volatile FrameCadence cadence;
    private static Handler frameHandler;
    static JSONObject info;
    /** Retain the bound LocalSocket so GC does not close the FD wrapped by LocalServerSocket. */
    static LocalSocket boundSocket;
    static LocalServerSocket server;
    static FileOutputStream owner;
    static FileLock ownerLock;
    static final Object captureLock=new Object();
    static volatile CaptureRequest pendingCapture;
    static final ConcurrentLinkedQueue<CaptureRequest> modelCaptures = new ConcurrentLinkedQueue<>();
    static java.util.function.Consumer<CaptureRequest> requestFrameCheck;
    // Owned by the frame handler, alongside the Bitmap and Q78 bytes.
    static long producedNanos, acquiredNanos;
    /** Keeps this screen's own power group awake for its lifetime (BUG-0044); null if unavailable. */
    static PowerManager.WakeLock screenWake;
    static Display screenDisplay;
    static long lastRewakeAt;
    /** Last capture, viewer frame request, host input or Agent action: renews screenWake (ScreenGuard.AWAKE_IDLE_MS). */
    static volatile long lastUseAt=SystemClock.elapsedRealtime();
    static final class CaptureRequest {
        final String id=UUID.randomUUID().toString();
        final long createdAt=SystemClock.elapsedRealtime();
        final CountDownLatch selected=new CountDownLatch(1), done=new CountDownLatch(1);
        final ModelCapture model;
        CaptureRequest(ModelCapture model) { this.model = model; }
        volatile byte[] result;
        volatile Exception error;
    }
    static final ExecutorService input=Executors.newSingleThreadExecutor();
    /** Whether the created display really is exempt from the lock screen (Display.FLAG_ALWAYS_UNLOCKED, hidden). */
    static boolean alwaysUnlocked(Display display) {
        try { Field f=Display.class.getDeclaredField("FLAG_ALWAYS_UNLOCKED"); f.setAccessible(true); return (display.getFlags()&f.getInt(null))!=0; }
        catch (Exception e) { return false; }
    }
    static int flag(String name) {
        try { Field f=DisplayManager.class.getDeclaredField(name); f.setAccessible(true); return f.getInt(null); }
        catch (Exception e) { return 0; }
    }
    /**
     * A screen wake lock tied to [displayId] keeps the screen's own power group awake (its idle
     * timeout would otherwise turn it STATE_OFF under the Agent) and wakes it now. Hidden API; a
     * platform without it keeps the SCREEN_OFF error path.
     */
    static void keepScreenAwake(Context ctx, int displayId) {
        try {
            PowerManager power=ctx.getSystemService(PowerManager.class);
            PowerManager.WakeLock lock=(PowerManager.WakeLock)PowerManager.class
                .getMethod("newWakeLock",int.class,String.class,int.class)
                .invoke(power,ScreenGuard.SCREEN_WAKE_FLAGS,"taku:independent-screen:"+slot.key,displayId);
            lock.setReferenceCounted(false);
            lock.acquire();
            screenWake=lock;
        } catch(Exception e) { System.err.println("screen wake lock unavailable: "+e); }
    }
    /** The screen is being used: keep it awake (re-acquiring wakes it if the idle release let it go). */
    static synchronized void screenUsed() {
        lastUseAt=SystemClock.elapsedRealtime();
        PowerManager.WakeLock lock=screenWake;
        if(lock!=null && !lock.isHeld()) {
            try { lock.acquire(); } catch(RuntimeException e) { System.err.println("screen wake: "+e); }
        }
    }
    /** Nothing has used the screen for AWAKE_IDLE_MS: let its group sleep (a kept screen must not drain the battery). */
    static synchronized void releaseIdleWake() {
        PowerManager.WakeLock lock=screenWake;
        if(lock==null || !lock.isHeld() || !ScreenGuard.idleWakeExpired(SystemClock.elapsedRealtime(),lastUseAt))return;
        try { lock.release(); } catch(RuntimeException e) { System.err.println("screen wake release: "+e); }
    }
    /**
     * An action is about to reach the screen: renew the wake lock and, if the screen went to sleep
     * after the idle release, wake it and wait until it is on (ScreenGuard.awaitOn).
     */
    static void wake() throws Exception {
        screenUsed();
        Display display=screenDisplay;
        if(display==null)return;
        ScreenGuard.awaitOn(display::getState,screenWake!=null,VirtualDisplayHost::rewakeScreen,
            SystemClock::elapsedRealtime,Thread::sleep);
    }
    /** Wakes the screen's group again: acquiring with ACQUIRE_CAUSES_WAKEUP is what wakes it. */
    static synchronized void rewakeScreen() {
        PowerManager.WakeLock lock=screenWake;
        if(lock==null)return;
        long now=SystemClock.elapsedRealtime();
        if(!ScreenGuard.rewakeDue(now,lastRewakeAt))return;
        lastRewakeAt=now;
        try { lock.release(); lock.acquire(); } catch(RuntimeException e) { System.err.println("screen wake: "+e); }
    }
    private static void shareWithShell(File path, int systemMode, int shellMode, int privateMode) throws IOException {
        try {
            int myUid = Os.getuid();
            StructStat st = Os.stat(path.getPath());
            if (st.st_uid != myUid) return;
            if (myUid == SHELL_UID) {
                Os.chmod(path.getPath(), shellMode);
                return;
            }
            try {
                Os.chown(path.getPath(), -1, SHELL_GID);
                Os.chmod(path.getPath(), systemMode);
            } catch (ErrnoException chownFailed) {
                if (Os.stat(path.getPath()).st_gid == SHELL_GID) {
                    Os.chmod(path.getPath(), systemMode);
                } else {
                    Os.chmod(path.getPath(), privateMode);
                }
            }
        } catch (ErrnoException error) {
            throw new IOException("Failed to set permissions on " + path, error);
        } catch (RuntimeException stub) {
            if (!"Stub!".equals(stub.getMessage())) throw stub;
        }
    }
    static void write(File file, String text) throws Exception {
        File temp=new File(file.getPath()+".tmp");
        try(FileOutputStream out=new FileOutputStream(temp)){out.write(text.getBytes(StandardCharsets.UTF_8));}
        shareWithShell(temp, 0640, 0644, 0600);
        if(!temp.renameTo(file)) throw new IOException("rename failed: "+file);
    }
    static int coordinate(String value,int limit){return Math.max(0,Math.min(limit-1,Integer.parseInt(value)));}
    static JSONObject status()throws Exception {
        FrameCadence.State policy=cadence.status();
        return new JSONObject(info.toString()).put("frameAt",frameAt)
            .put("mirrorIntervalMs",policy.viewerInterval())
            .put("cadence",new JSONObject().put("enabled",policy.enabled())
                .put("status",policy.status()).put("viewing",policy.viewing())
                .put("revision",policy.revision()).put("epoch",policy.epoch())
                .put("intervalMs",policy.intervalMs())).put("frameElapsedMs",frameElapsedMs)
            .put("frameSequence",frameSequence).put("modelCapture",true).put("transport","android-local-socket")
            .put("keptAwake",screenWake!=null&&screenWake.isHeld());
    }
    static void requireGeneration(String expected)throws IOException {
        DisplaySlot.requireSameGeneration(expected,generation);
        if(!running)throw new IOException("Screen is stopping");
    }
    static byte[] handle(String[] p)throws Exception {
        if (!running) throw new IOException("Screen is stopping");
        if(p.length==1 && p[0].equals("frame")){
            screenUsed();
            frameHandler.post(cadence::viewed);
            return jpeg;
        }
        if(p.length==2 && (p[0].equals("pace")||p[0].equals("unpace"))){
            requireGeneration(p[1]);
            boolean on=p[0].equals("pace");
            CountDownLatch applied=new CountDownLatch(1);
            frameHandler.post(()->{
                if(running)cadence.configure(on);
                applied.countDown();
            });
            if(!applied.await(1,TimeUnit.SECONDS))throw new IOException("PENDING_CHECK_STATUS");
            requireGeneration(p[1]);
            return status().toString().getBytes(StandardCharsets.UTF_8);
        }
        if(p.length==1 && p[0].equals("status"))return status().toString().getBytes(StandardCharsets.UTF_8);
        // Before the broker's own open/tap/swipe/touch/typing step: one renewal path for every action.
        if(p.length<=2 && p[0].equals("wake")){
            if(p.length==2)requireGeneration(p[1]);
            wake();
            return status().toString().getBytes(StandardCharsets.UTF_8);
        }
        if (p.length == 5 && p[0].equals("model-capture")) {
            requireGeneration(p[1]);
            screenUsed();
            ModelCapture options = ModelCapture.parse(p);
            CaptureRequest capture = new CaptureRequest(options);
            modelCaptures.add(capture);
            try {
                requestFrameCheck.accept(capture);
                if (!options.awaitSelection(capture.selected)) {
                    requireGeneration(p[1]);
                    throw new IOException(options.afterInput() ? "NO_NEW_FRAME" : "Capture timed out");
                }
                if (!capture.done.await(2, TimeUnit.SECONDS)) throw new IOException("Frame encoding timed out");
                if (capture.error != null) throw capture.error;
                requireGeneration(p[1]);
                return capture.result;
            } finally {
                modelCaptures.remove(capture);
            }
        }
        if(p.length==2 && p[0].equals("capture")){
            requireGeneration(p[1]);
            screenUsed();
            synchronized(captureLock){
                requireGeneration(p[1]);
                CaptureRequest capture=new CaptureRequest(null);pendingCapture=capture;
                try{
                    if(!capture.done.await(5,TimeUnit.SECONDS))throw new IOException("Capture timed out waiting for a rendered frame");
                    if(capture.error!=null)throw capture.error;
                    return capture.result;
                }finally{if(pendingCapture==capture)pendingCapture=null;}
            }
        }
        String[] command;
        if(p.length==3 && p[0].equals("tap"))command=new String[]{"/system/bin/input","-d",Integer.toString(displayId),"tap",Integer.toString(coordinate(p[1],WIDTH)),Integer.toString(coordinate(p[2],HEIGHT))};
        else if(p.length==6 && p[0].equals("swipe"))command=new String[]{"/system/bin/input","-d",Integer.toString(displayId),"swipe",Integer.toString(coordinate(p[1],WIDTH)),Integer.toString(coordinate(p[2],HEIGHT)),Integer.toString(coordinate(p[3],WIDTH)),Integer.toString(coordinate(p[4],HEIGHT)),Integer.toString(Math.max(100,Math.min(1500,Integer.parseInt(p[5]))))};
        else if(p.length==2 && p[0].equals("key") && (p[1].equals("4")||p[1].equals("66")||p[1].equals("67")))command=new String[]{"/system/bin/input","-d",Integer.toString(displayId),"keyevent",p[1]};
        else if(p.length==2 && p[0].equals("launch") && p[1].equals("clock"))command=new String[]{"/system/bin/am","start","--display",Integer.toString(displayId),"-n","com.android.deskclock/.DeskClock"};
        else throw new IllegalArgumentException("unsupported mirror command");
        wake();
        input.submit(()->{Process process=new ProcessBuilder(command).redirectErrorStream(true).start();try(InputStream in=process.getInputStream()){byte[] buffer=new byte[512];while(in.read(buffer)!=-1){}}if(process.waitFor()!=0)throw new IOException("display input failed");return null;}).get();
        return new JSONObject().put("ok",true).put("displayId",displayId).toString().getBytes(StandardCharsets.UTF_8);
    }
    static boolean isCallerAuthorized(int uid) {
        return uid == 0 || uid == 1000 || uid == 2000;
    }

    private static void serve(LocalSocket client, Handler handler, Runnable shutdown) {
        boolean stopping = false;
        try (LocalSocket socket = client) {
            socket.setSoTimeout(10000);
            BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            DataOutputStream out = new DataOutputStream(socket.getOutputStream());
            String request;
            while (running && (request = reader.readLine()) != null) {
                if (request.length() > 256) throw new IOException("oversized command");
                String[] parts = request.trim().split(" +");
                byte[] result;
                try {
                    if (parts.length == 2 && parts[0].equals("stop")) {
                        synchronized (VirtualDisplayHost.class) {
                            requireGeneration(parts[1]);
                            result = status().put("stopping", true).toString().getBytes(StandardCharsets.UTF_8);
                            running = false;
                            stopping = true;
                        }
                    } else {
                        result = handle(parts);
                    }
                } catch (Exception e) {
                    result = ("error: " + e.getMessage()).getBytes(StandardCharsets.UTF_8);
                }
                out.writeInt(result.length);
                out.write(result);
                out.flush();
            }
        } catch (IOException ignored) {
        } finally {
            if (stopping) handler.post(shutdown);
        }
    }

    private static void startServer(Handler handler, Runnable shutdown) throws IOException {
        File socketDir = slot.socketFile.getParentFile();
        if (socketDir != null && !socketDir.exists()) socketDir.mkdirs();
        slot.checkSocketDirectory();
        Path socketPath = slot.socketFile.toPath();
        if (Files.exists(socketPath, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isDirectory(socketPath, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Mirror socket path is a directory: " + slot.socketFile);
            }
            Files.delete(socketPath);
        }
        LocalSocket raw = new LocalSocket(LocalSocket.SOCKET_STREAM);
        try {
            raw.bind(new LocalSocketAddress(slot.socketFile.getPath(), LocalSocketAddress.Namespace.FILESYSTEM));
            shareWithShell(slot.socketFile, 0660, 0666, 0600);
            server = new LocalServerSocket(raw.getFileDescriptor());
            boundSocket = raw;
        } catch (Exception failure) {
            try { raw.close(); } catch (IOException ignored) {}
            try { Files.deleteIfExists(socketPath); } catch (IOException ignored) {}
            if (failure instanceof IOException) throw (IOException) failure;
            throw new IOException("Failed to bind mirror socket", failure);
        }
        Thread accept = new Thread(() -> {
            while (running) {
                try {
                    LocalSocket client = server.accept();
                    int uid = client.getPeerCredentials().getUid();
                    if(!isCallerAuthorized(uid)){client.close();continue;}
                    Thread worker = new Thread(() -> serve(client, handler, shutdown), "mirror-client");
                    worker.setDaemon(true);
                    worker.start();
                } catch (IOException e) {
                    if (running) System.err.println("mirror socket: " + e);
                }
            }
        }, "mirror-server");
        accept.setDaemon(true);
        accept.start();
    }

    private static Bitmap copyFrame(Image image) throws IOException {
        try (SyncFence fence = image.getFence(); HardwareBuffer buffer = image.getHardwareBuffer()) {
            if (fence.isValid() && !fence.await(FRAME_FENCE_TIMEOUT)) throw new IOException("Frame fence timed out");
            if (buffer == null) throw new IOException("Frame buffer is missing");
            Bitmap hardware = Bitmap.wrapHardwareBuffer(buffer, null);
            if (hardware == null) throw new IOException("Frame buffer is not readable");
            try {
                Bitmap frame = hardware.copy(Bitmap.Config.ARGB_8888, false);
                if (frame == null) throw new IOException("Frame copy failed");
                return frame;
            } finally {
                hardware.recycle();
            }
        }
    }
    private static void capture(Display display, Bitmap frame, ByteBuffer pixels, CaptureRequest pending, File request) {
        ModelCapture model = pending == null ? null : pending.model;
        try {
            if (model == null && frame == null) return;
            int state = display.getState();
            if (!ScreenGuard.screenOn(state)) {
                long age = pending == null ? System.currentTimeMillis() - request.lastModified()
                        : SystemClock.elapsedRealtime() - pending.createdAt;
                if ((model == null || !model.afterInput()) && screenWake != null && ScreenGuard.awaitWake(age)) {
                    rewakeScreen();
                    return;
                }
            }
            try {
                ScreenGuard.requireScreenOn(state);
                if (frame == null || (model != null && !model.accepts(frameSequence, producedNanos, acquiredNanos))) return;
                if (model != null) pending.selected.countDown();
                pixels.clear();
                frame.copyPixelsToBuffer(pixels);
                pixels.flip();
                ScreenGuard.requireNotBlack(ScreenGuard.isBlackRgba(pixels, WIDTH, HEIGHT, frame.getRowBytes(), 4));
            } catch (IOException refused) {
                if (pending == null) request.delete();
                throw refused;
            }
            JSONObject result = new JSONObject(info.toString())
                .put("capturedAt", System.currentTimeMillis()).put("frameAt", frameAt)
                .put("frameElapsedMs", frameElapsedMs).put("frameAgeMs", SystemClock.elapsedRealtime() - frameElapsedMs)
                .put("frameSequence", frameSequence).put("captureRequestId", pending == null ? "legacy" : pending.id)
                .put("displayState", ScreenGuard.stateName(state)).put("keptAwake", screenWake != null && screenWake.isHeld());
            if (model != null) {
                pending.result = model.packet(result.put("frameTimestampNanos", producedNanos), jpeg,
                        out -> encodePng(frame, out));
            } else {
                File temp = new File(DIR, "screen.png.tmp");
                try (FileOutputStream out = new FileOutputStream(temp)) { encodePng(frame, out); }
                shareWithShell(temp, 0640, 0644, 0600);
                if (!temp.renameTo(new File(DIR, "screen.png"))) throw new IOException("PNG rename failed");
                write(new File(DIR, "capture.json"), result.toString());
                request.delete();
                if (pending != null) pending.result = result.toString().getBytes(StandardCharsets.UTF_8);
            }
        } catch (Exception error) {
            if (pending != null) pending.error = error;
            else System.err.println("capture: " + error);
        }
        if (pending != null) { pending.done.countDown(); pending.selected.countDown(); }
    }

    private static void encodePng(Bitmap frame, OutputStream out) throws IOException {
        if (!frame.compress(Bitmap.CompressFormat.PNG, 100, out)) throw new IOException("PNG encoding failed");
    }

    public static void main(String[] args) throws Exception {
        slot=DisplaySlot.hostArguments(args);DIR=slot.directory;SOCKET=slot.socket;
        slot.checkDirectory();
        DIR.mkdirs();
        slot.checkDirectory();
        if (!slot.key.equals("default")) shareWithShell(DIR.getParentFile(), 03770, 03770, 0700);
        shareWithShell(DIR, 03770, 03770, 0700);
        String lockPath = new File(DIR, "host.lock").getPath();
        int lockFlags = OsConstants.O_WRONLY | OsConstants.O_NOFOLLOW
                | OsConstants.O_NONBLOCK | OsConstants.O_CLOEXEC;
        FileDescriptor hostLock;
        try {
            hostLock = Os.open(lockPath, lockFlags, 0);
        } catch (ErrnoException missing) {
            if (missing.errno != OsConstants.ENOENT) throw missing;
            try {
                hostLock = Os.open(lockPath, lockFlags | OsConstants.O_CREAT | OsConstants.O_EXCL, 0660);
            } catch (ErrnoException raced) {
                if (raced.errno != OsConstants.EEXIST) throw raced;
                hostLock = Os.open(lockPath, lockFlags, 0);
            }
        }
        StructStat lockStat = Os.fstat(hostLock);
        if (!OsConstants.S_ISREG(lockStat.st_mode) || lockStat.st_nlink != 1) {
            Os.close(hostLock);
            throw new IOException("Expected a regular, single-link host lock file");
        }
        owner = new FileOutputStream(hostLock);
        if (lockStat.st_uid == Os.getuid() && lockStat.st_gid == SHELL_GID)
            Os.fchmod(hostLock, 0660);
        ownerLock=owner.getChannel().tryLock();
        if(ownerLock==null){System.err.println("Display host already owns the lock");System.exit(0);return;}
        // Only the new lock owner may clear stale requests from a previous run.
        new File(DIR,"capture.request").delete();
        new File(DIR,"display.id").delete();
        Looper.prepareMainLooper();
        Object thread=Class.forName("android.app.ActivityThread").getMethod("systemMain").invoke(null);
        Context ctx=(Context)thread.getClass().getMethod("getSystemContext").invoke(thread);
        // A standalone shell-owned screen must be attributed to the shell package.
        Context displayContext=Os.getuid()==SHELL_UID
                ? ctx.createPackageContext("com.android.shell",0) : ctx;
        DisplayManager manager=(DisplayManager)displayContext.getSystemService(Context.DISPLAY_SERVICE);
        Handler handler=new Handler(Looper.getMainLooper());
        ImageReader reader=ImageReader.newInstance(WIDTH,HEIGHT,ImageFormat.PRIVATE,3,
                HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE);
        // Includes VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP: the power key sleeping the default
        // display group must not turn this screen STATE_OFF under a running task (BUG-0034).
        int baseFlags=ScreenGuard.virtualDisplayFlags(DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY,VirtualDisplayHost::flag);
        // Also always unlocked, so the lock screen's Keyguard sleep token cannot stop the task's
        // Apps (BUG-0034); without the permission the screen is created as before.
        int flags=ScreenGuard.alwaysUnlockedFlags(baseFlags,VirtualDisplayHost::flag);
        VirtualDisplay created;
        try { created=manager.createVirtualDisplay(slot.name,WIDTH,HEIGHT,DENSITY,reader.getSurface(),flags); }
        catch(SecurityException refused) {
            if(flags==baseFlags)throw refused;
            System.err.println("always-unlocked screen refused, creating a lockable one: "+refused);
            flags=baseFlags;
            created=manager.createVirtualDisplay(slot.name,WIDTH,HEIGHT,DENSITY,reader.getSurface(),flags);
        }
        final VirtualDisplay vd=created;
        if(vd==null)throw new IOException("createVirtualDisplay returned null");
        Display display=vd.getDisplay();displayId=display.getDisplayId();screenDisplay=display;
        keepScreenAwake(ctx,displayId);
        info=new JSONObject().put("displayId",displayId).put("name",display.getName()).put("width",WIDTH).put("height",HEIGHT).put("density",DENSITY).put("flags",flags).put("uid",android.os.Process.myUid()).put("pid",android.os.Process.myPid()).put("mirrorSocket",SOCKET)
            .put("alwaysUnlocked",alwaysUnlocked(display))
            .put("screenKey",slot.key).put("generation",generation).put("stateDirectory",DIR.getPath());
        final Bitmap[] latest={null};
        ByteBuffer pixels=ByteBuffer.allocateDirect(WIDTH*HEIGHT*4);
        File request = new File(DIR, "capture.request");
        Runnable capture = () -> {
            CaptureRequest pending = pendingCapture;
            if (pending != null ? pending.done.getCount() != 0 : request.exists())
                capture(display, latest[0], pixels, pending, request);
            for (CaptureRequest model : modelCaptures)
                if (model.done.getCount() != 0) capture(display, latest[0], pixels, model, request);
        };
        FrameCoalescer frames=new FrameCoalescer(android.os.SystemClock::uptimeMillis,new FrameCoalescer.Scheduler(){
            public void postDelayed(Runnable task,long delayMs){handler.postDelayed(task,delayMs);}
            public void remove(Runnable task){handler.removeCallbacks(task);}
        },FrameCadence.DEFAULT_MS,()->{try{
            if (!running) return;
            Bitmap frame;
            long timestamp, acquired, now;
            try (Image image=reader.acquireLatestImage()) {
                if(image==null)return;
                acquired=System.nanoTime();
                now=SystemClock.elapsedRealtime();
                timestamp=image.getTimestamp();
                frame=copyFrame(image);
            }
            ByteArrayOutputStream bytes=new ByteArrayOutputStream();
            if(!frame.compress(Bitmap.CompressFormat.JPEG,78,bytes)){frame.recycle();throw new IOException("JPEG encoding failed");}
            if(latest[0]!=null)latest[0].recycle();latest[0]=frame;
            producedNanos=timestamp;acquiredNanos=acquired;
            jpeg=bytes.toByteArray();frameAt=System.currentTimeMillis();frameElapsedMs=now;frameSequence++;
            // A pending capture must see this final frame even if no later frame arrives.
            capture.run();
        }catch(Exception e){System.err.println("frame: "+e);}});
        // Do not acquire-and-discard inside the throttle window: the last UI frame
        // may be the only remaining notification after a short drag or animation.
        ExecutorService policyWorker=Executors.newSingleThreadExecutor();
        frameHandler=handler;
        cadence=new FrameCadence(SystemClock::elapsedRealtime,handler::post,policyWorker,
                new FrameProgram(ctx),()->jpeg.length,frames::setIntervalMs);
        reader.setOnImageAvailableListener(r->frames.onFrameAvailable(),handler);
        requestFrameCheck = model -> handler.post(() -> {
            if (model.done.getCount() != 0 && modelCaptures.contains(model)
                    && (model.model.afterInput() || !frames.hasPendingFrame()))
                capture(display, latest[0], pixels, model, request);
        });
        startServer(handler, () -> {
            cadence.close();
            policyWorker.shutdownNow();
            frames.close();
            reader.setOnImageAvailableListener(null,null);
            try {
                try { server.close(); } catch(IOException e) { System.err.println("socket close: " + e); }
                if (boundSocket != null) { try { boundSocket.close(); } catch(IOException e) { System.err.println("bound socket close: " + e); } }
                try { Files.deleteIfExists(slot.socketFile.toPath()); } catch(IOException e) { System.err.println("socket unlink: " + e); }
                input.shutdownNow();
                if(screenWake!=null){try{screenWake.release();}catch(RuntimeException e){System.err.println("screen wake release: "+e);}}
                try { vd.release(); } catch(RuntimeException e) { System.err.println("display release: "+e); }
                try { reader.close(); } catch(RuntimeException e) { System.err.println("reader close: "+e); }
                if(latest[0]!=null)latest[0].recycle();
            } finally {
                new File(DIR,"display.id").delete();
                System.exit(0);
            }
        });
        write(new File(DIR,"display.json"),info.toString(2));
        write(new File(DIR,"display.id"),Integer.toString(displayId));
        System.out.println(info.toString());System.out.flush();
        handler.post(new Runnable(){public void run(){if(!running)return;try{
            cadence.tick();
            releaseIdleWake();
            // Static screens need no new producer frame. If an update is queued,
            // its consumer above will export it instead of returning the old cache.
            if(!frames.hasPendingFrame())capture.run();
        }catch(Exception e){System.err.println("capture: "+e);}handler.postDelayed(this,200);}});
        Looper.loop();
    }
}
