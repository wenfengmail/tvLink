package dev.tvlink.phone;

import android.view.Surface;
import android.os.ParcelFileDescriptor;
import dev.tvlink.phone.ISourceAppOpsJournal;

interface IShellDiagnostics {
    void destroy() = 16777114;
    int runtimeUid() = 0;
    String probeRuntime(in IBinder owner) = 1;
    int launch(in IBinder owner, String component) = 2;
    String attach(in IBinder owner, in Surface surface) = 3;
    boolean input(in IBinder owner, int control, float x, float y) = 4;
    void stop(in IBinder owner) = 5;
    boolean targetPresent(in IBinder owner) = 6;
    int launchLifecycleFixture(in IBinder owner) = 7;
    void killLifecycleDisplayOwner(in IBinder owner) = 8;
    void quiesce(in IBinder owner) = 9;
    boolean launchEligible(String component) = 10;
    String wifiLinkSnapshot() = 11;
    boolean sourceEligible() = 12;
    int launchSource(in IBinder owner) = 13;
    boolean sourceReady(in IBinder owner) = 14;
    long[] sourceBoundary(in IBinder owner) = 15;
    int sourceState(in IBinder owner) = 16;
    String launchSourceAttached(in IBinder owner, in Surface surface) = 17;
    long[] sourceDisplayTiming(in IBinder owner) = 18;
    ParcelFileDescriptor openTargetAudio(in IBinder owner) = 19;
    void closeTargetAudio(in IBinder owner) = 20;
    String launchSourceAttachedAudio(in IBinder owner, in Surface surface) = 21;
    ParcelFileDescriptor openTargetAudioIncarnation(in IBinder owner, in IBinder incarnation) = 22;
    boolean closeTargetAudioIncarnation(in IBinder owner, in IBinder incarnation) = 23;
    String observeLocalSuppressionCapability(in IBinder owner, in IBinder incarnation) = 24;
    String observeSourceAppOps(in IBinder owner, in IBinder incarnation, boolean explicitOptIn, boolean newRunClaimed) = 25;
    String applySourceAppOps(in IBinder owner, in IBinder incarnation, long request, long generation, boolean admitted, long sent, long nonzero, ISourceAppOpsJournal journal) = 26;
    String recoverSourceAppOps(String record, ISourceAppOpsJournal journal) = 27;
    String applySourceAudioSession(in IBinder owner, in IBinder incarnation, long request, long generation, long sent, long nonzero, ISourceAppOpsJournal journal) = 28;
    boolean renewSourceAudioSession(in IBinder owner, in IBinder incarnation, long request, long generation, long sequence) = 29;
}
