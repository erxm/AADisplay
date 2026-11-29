package io.github.nitsuya.aa.display.xposed;

import android.view.Surface;
import android.view.SurfaceControl;
import io.github.nitsuya.aa.display.xposed.IVirtualDisplayCreatedListener;
import io.github.nitsuya.aa.display.model.RecentTask;

interface ICoreManager {

    String getVersionName();
    int getVersionCode();
    int getUid();
    long getBuildTime();

    void onCreateDisplay(int with, int height, int densityDpi, in Surface surface, IVirtualDisplayCreatedListener listener);
    void setDisplaySurface(in Surface surface);
    void onDestroyDisplay();

    void startLauncher();
    void startActivity(String packageName, int userId);
    void startTaskId(int taskId, String packageName, int userId);
    void moveTaskId(int taskId, boolean isVirtualDisplay);
    void moveTaskToFront(int taskId);
    void moveSecondTaskToFront();
    void removeTask(int taskId);
    void pressKey(int action);
    void touch(in MotionEvent motionEvent);
    void toggleDisplayPower();
    void displayPower(boolean displayPower);

    void addMirror(in SurfaceControl surfaceControl);
    void removeMirror(in SurfaceControl surfaceControl);

    RecentTask getRecentTask();

    void testCode(String action);
    void toast(String msg);
    void printLog(String tag, String msg);

    /**
     * gearhead :projection / :car report Coolwalk rail snapshot for display-profile settle.
     * phase is RailPhase.code. Appended at end to keep existing Stub ordinals stable.
     */
    oneway void reportCoolwalkRailSnapshot(int phase, int touchRailWidthPx, int fullHuWidthPx, int facetDisplayId);

    /**
     * Returns int[4]: phase, touchRailWidthPx, fullHuWidthPx, facetDisplayId.
     */
    int[] getCoolwalkRailSnapshot();

    /** SystemClock.uptimeMillis of the latest gearhead soft reconnect; 0 if none. */
    long getCoolwalkReconnectEpochMs();

    /**
     * system_server -> AADisplay: gearhead cannot reliably deliver package-targeted
     * broadcasts on Android 13+, so relay the full-bleed signal through the system uid.
     */
    oneway void notifyCoolwalkFullBleed();

    /**
     * AAP route B: the VirtualDisplay was created by the app process (healthy SF
     * composition); system_server only takes over task hosting / input injection /
     * mirroring / phone-side DisplayWindow. Appended at end to keep Stub ordinals stable.
     */
    void onExternalDisplayAttached(int displayId, int width, int height, int densityDpi, IVirtualDisplayCreatedListener listener);

    /**
     * App 刚切换投屏路线。route=aap 时 system_server 立即拆掉仍在运行的原版会话，
     * 避免它继续占用车机；门禁本身每次建屏都会实时读配置。末尾追加，保持 Stub ordinal 稳定。
     */
    oneway void notifyRouteChanged(String route);

    /**
     * AAP 无线：system_server 侧主动发起一次已配对车机的 HFP 连接。
     * 车机蓝牙不主动回连时，先建立 ACL，AAP 服务随后才能 RFCOMM/WPP。
     * 返回是否已把连接请求交给 BluetoothHeadset；结果异步，调用方再轮询 ACL。
     */
    boolean connectBluetoothProfiles(String address);

    /**
     * AAP 视频：由 system_server 创建虚拟屏（保留 ALWAYS_UNLOCKED），App 只提供
     * GL 消费者的 surface。App uid 自建 VD 无法脱离默认 display group，Dozing 时
     * 会跟着手机屏一起休眠；system_server 建屏才能锁屏继续出画。
     */
    void onCreateAapDisplay(int width, int height, int densityDpi, in Surface surface, IVirtualDisplayCreatedListener listener);

    /**
     * AAP 媒体音频：system_server 用 REMOTE_SUBMIX 采集手机播放混音（48 kHz stereo s16）。
     * App 通过 [pullAapAudio] 取 PCM；会话结束必须关掉。末尾追加，保持 Stub ordinal 稳定。
     */
    void setAapAudioEnabled(boolean enabled);

    /** AAP 媒体音频：最多拉取 maxBytes 的 s16 PCM；空数组表示暂时没有新数据。 */
    byte[] pullAapAudio(int maxBytes);

    /** AAP 媒体音频采集是否正在运行（诊断用）。 */
    boolean isAapAudioArmed();
}
