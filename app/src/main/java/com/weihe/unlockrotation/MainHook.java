package com.weihe.unlockrotation;

import android.content.ComponentName;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam;
import io.github.libxposed.api.XposedModuleInterface.SystemServerStartingParam;

/**
 * 按应用动态启用底层 ignoreOrientationRequest，解除竖屏锁定
 * 同时保留三星原生桌面/锁屏开关。
 * 基于 libxposed API 102，hook system_server 中的
 * com.android.server.wm.DisplayArea#getIgnoreOrientationRequest。
 */
public class MainHook extends XposedModule {
    private static final String TAG = "UnlockRotation";
    private static final String DISPLAY_AREA = "com.android.server.wm.DisplayArea";
    private static final String METHOD = "getIgnoreOrientationRequest";

    // 反射元数据二级缓存，消除高频 Hook 时的继承链查找与 NoSuchField/MethodException 开销
    private static final Object NOT_FOUND = new Object();
    private static final ConcurrentHashMap<Class<?>, ConcurrentHashMap<String, Object>> FIELD_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Class<?>, ConcurrentHashMap<String, Object>> METHOD_CACHE = new ConcurrentHashMap<>();

    // RemotePreferences 配置键（与 MainActivity 保持一致，避免跨进程引用 XposedModule 子类）
    public static final String PREFS_GROUP = "unlock_rotation_prefs";
    public static final String KEY_MODULE_ENABLED = "module_enabled";
    public static final String KEY_EXCLUDE_HOME = "exclude_home_launcher";
    public static final String KEY_EXCLUDED_PACKAGES = "excluded_packages";

    // 默认排除的系统组件：交还三星原生控制中心（桌面、锁屏、通话、拨号、相机、AOD、Pay、侧边面板）
    public static final Set<String> DEFAULT_EXCLUDED_PACKAGES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "com.sec.android.app.camera",
            "com.sec.android.app.launcher",
            "com.samsung.android.incallui",
            "com.samsung.android.dialer",
            "com.android.systemui",
            "com.samsung.android.app.aodservice",
            "com.samsung.android.spay",
            "com.samsung.android.app.cocktailbarservice"
    )));

    // 动态桌面识别哨兵值与转场焦点防闪屏兜底缓存
    private static final String HOME_SENTINEL = "<HOME>";
    private static final long FOCUS_FALLBACK_TIMEOUT_MS = 1500L;
    private static volatile String sLastFocusedPkg = null;
    private static volatile long sLastFocusedTimeMs = 0L;

    // 实时热更新配置状态（由 RemotePreferences 同步，无需重启）
    private volatile boolean mModuleEnabled = true;
    private volatile boolean mExcludeHomeLauncher = true;
    private volatile Set<String> mExcludedPackages = DEFAULT_EXCLUDED_PACKAGES;
    @SuppressWarnings("FieldCanBeLocal")
    private SharedPreferences mRemotePrefs;
    // 强引用保存监听器，防止被 SharedPreferences 的 WeakHashMap 回收
    private SharedPreferences.OnSharedPreferenceChangeListener mPrefsListener;

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        log(Log.INFO, TAG, "loaded in " + param.getProcessName()
                + ", framework " + getFrameworkName()
                + " (" + getFrameworkVersionCode() + "), API " + getApiVersion());
    }

    @Override
    public void onSystemServerStarting(SystemServerStartingParam param) {
        log(Log.INFO, TAG, "onSystemServerStarting");
        initRemotePreferences();
        installHooks(param.getClassLoader());
    }

    /** 初始化 RemotePreferences 并注册实时变更监听。 */
    private void initRemotePreferences() {
        try {
            SharedPreferences prefs = getRemotePreferences(PREFS_GROUP);
            if (prefs == null) {
                log(Log.WARN, TAG, "RemotePreferences unavailable, using default config");
                return;
            }
            mRemotePrefs = prefs;
            reloadPreferences(prefs);
            mPrefsListener = (sharedPreferences, key) -> {
                reloadPreferences(sharedPreferences);
                log(Log.INFO, TAG, "Preferences updated (key=" + key
                        + ", enabled=" + mModuleEnabled
                        + ", excludeHome=" + mExcludeHomeLauncher
                        + ", excludedCount=" + mExcludedPackages.size() + ")");
            };
            prefs.registerOnSharedPreferenceChangeListener(mPrefsListener);
            log(Log.INFO, TAG, "RemotePreferences loaded (enabled=" + mModuleEnabled
                    + ", excludeHome=" + mExcludeHomeLauncher
                    + ", excludedCount=" + mExcludedPackages.size() + ")");
        } catch (Throwable t) {
            log(Log.WARN, TAG, "Init RemotePreferences failed, using defaults: " + t.getMessage());
        }
    }

    private void reloadPreferences(SharedPreferences prefs) {
        if (prefs == null) {
            return;
        }
        try {
            mModuleEnabled = prefs.getBoolean(KEY_MODULE_ENABLED, true);
            mExcludeHomeLauncher = prefs.getBoolean(KEY_EXCLUDE_HOME, true);
            if (prefs.contains(KEY_EXCLUDED_PACKAGES)) {
                Set<String> saved = prefs.getStringSet(KEY_EXCLUDED_PACKAGES, null);
                if (saved != null) {
                    mExcludedPackages = Collections.unmodifiableSet(new HashSet<>(saved));
                } else {
                    mExcludedPackages = Collections.emptySet();
                }
            } else {
                mExcludedPackages = DEFAULT_EXCLUDED_PACKAGES;
            }
        } catch (Throwable t) {
            log(Log.WARN, TAG, "Reload preferences failed: " + t.getMessage());
        }
    }

    private void installHooks(ClassLoader classLoader) {
        if (classLoader == null) {
            log(Log.ERROR, TAG, "system server classloader is null");
            return;
        }
        try {
            Class<?> displayArea = Class.forName(DISPLAY_AREA, false, classLoader);
            int count = 0;
            for (Method method : displayArea.getDeclaredMethods()) {
                if (!method.getName().equals(METHOD)) {
                    continue;
                }
                try {
                    hook(method)
                            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .intercept(chain -> {
                                Object result = chain.proceed();
                                // 总开关关闭或系统本身已允许则直接放行
                                if (!mModuleEnabled || Boolean.TRUE.equals(result)) {
                                    return result;
                                }
                                String focusedPkg = getFocusedPackageName(chain.getThisObject(), mExcludeHomeLauncher);
                                // 无法识别焦点应用、默认桌面或属于排除列表时保持原值 false
                                if (focusedPkg == null
                                        || HOME_SENTINEL.equals(focusedPkg)
                                        || mExcludedPackages.contains(focusedPkg)) {
                                    return result;
                                }
                                // 第三方应用：复现 wm set-ignore-orientation-request true
                                return true;
                            });
                    count++;
                } catch (Throwable t) {
                    log(Log.ERROR, TAG, "hook " + method + " failed: " + t.getMessage());
                }
            }
            if (count > 0) {
                deoptimizeCallers(displayArea, classLoader);
            }
            log(Log.INFO, TAG, "Hooked " + METHOD + " (count=" + count + ")");
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "Hook Error: " + t.getMessage(), t);
        }
    }

    /**
     * 反优化可能将 getIgnoreOrientationRequest() 内联的调用者方法，
     * 防止 ART AOT/JIT 内联导致 Hook 不触发。
     */
    private void deoptimizeCallers(Class<?> displayAreaClass, ClassLoader classLoader) {
        int deoptCount = 0;
        deoptCount += deoptimizeMethodsByName(displayAreaClass, "getOrientation", "shouldIgnoreOrientationRequest");
        try {
            Class<?> taskDisplayArea = Class.forName("com.android.server.wm.TaskDisplayArea", false, classLoader);
            deoptCount += deoptimizeMethodsByName(taskDisplayArea, "getOrientation");
        } catch (Throwable ignored) {
        }
        try {
            Class<?> displayContent = Class.forName("com.android.server.wm.DisplayContent", false, classLoader);
            deoptCount += deoptimizeMethodsByName(displayContent, "updateOrientation", "getOrientation");
        } catch (Throwable ignored) {
        }
        log(Log.INFO, TAG, "Deoptimized caller methods (count=" + deoptCount + ")");
    }

    private int deoptimizeMethodsByName(Class<?> clazz, String... methodNames) {
        if (clazz == null) {
            return 0;
        }
        int count = 0;
        Set<String> targets = new HashSet<>(Arrays.asList(methodNames));
        for (Method m : clazz.getDeclaredMethods()) {
            if (targets.contains(m.getName())) {
                try {
                    if (deoptimize(m)) {
                        count++;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return count;
    }

    /** 带二级缓存的字段反射读取（支持沿父类继承链查找）。 */
    private static Object getField(Object obj, String name) {
        if (obj == null) {
            return null;
        }
        Class<?> startClass = obj.getClass();
        ConcurrentHashMap<String, Object> classFields = FIELD_CACHE.get(startClass);
        if (classFields == null) {
            classFields = new ConcurrentHashMap<>();
            ConcurrentHashMap<String, Object> prev = FIELD_CACHE.putIfAbsent(startClass, classFields);
            if (prev != null) {
                classFields = prev;
            }
        }
        Object cached = classFields.get(name);
        if (cached == null) {
            Field found = null;
            Class<?> clazz = startClass;
            while (clazz != null) {
                try {
                    Field field = clazz.getDeclaredField(name);
                    field.setAccessible(true);
                    found = field;
                    break;
                } catch (NoSuchFieldException e) {
                    clazz = clazz.getSuperclass();
                } catch (Throwable ignored) {
                    break;
                }
            }
            cached = (found != null) ? found : NOT_FOUND;
            classFields.put(name, cached);
        }
        if (cached == NOT_FOUND) {
            return null;
        }
        try {
            return ((Field) cached).get(obj);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 带二级缓存的无参方法反射调用（支持沿父类继承链查找）。 */
    private static Object callMethod(Object obj, String name) {
        if (obj == null) {
            return null;
        }
        Class<?> startClass = obj.getClass();
        ConcurrentHashMap<String, Object> classMethods = METHOD_CACHE.get(startClass);
        if (classMethods == null) {
            classMethods = new ConcurrentHashMap<>();
            ConcurrentHashMap<String, Object> prev = METHOD_CACHE.putIfAbsent(startClass, classMethods);
            if (prev != null) {
                classMethods = prev;
            }
        }
        Object cached = classMethods.get(name);
        if (cached == null) {
            Method found = null;
            Class<?> clazz = startClass;
            while (clazz != null) {
                try {
                    Method method = clazz.getDeclaredMethod(name);
                    method.setAccessible(true);
                    found = method;
                    break;
                } catch (NoSuchMethodException e) {
                    clazz = clazz.getSuperclass();
                } catch (Throwable ignored) {
                    break;
                }
            }
            cached = (found != null) ? found : NOT_FOUND;
            classMethods.put(name, cached);
        }
        if (cached == NOT_FOUND) {
            return null;
        }
        try {
            return ((Method) cached).invoke(obj);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * 从 DisplayArea 找到当前焦点应用包名；
     * 锁屏界面返回 systemui，默认桌面返回 HOME_SENTINEL，转场瞬间使用最近焦点兜底防闪屏。
     */
    private static String getFocusedPackageName(Object displayArea, boolean excludeHomeLauncher) {
        try {
            Object displayContent = getField(displayArea, "mDisplayContent");
            if (displayContent == null) {
                displayContent = callMethod(displayArea, "getDisplayContent");
            }
            if (displayContent == null) {
                return null;
            }

            // 锁屏界面放行，交由三星原生"锁定屏幕"开关控制
            Object displayPolicy = callMethod(displayContent, "getDisplayPolicy");
            if (displayPolicy != null && Boolean.TRUE.equals(callMethod(displayPolicy, "isKeyguardShowing"))) {
                sLastFocusedPkg = null;
                sLastFocusedTimeMs = 0L;
                return "com.android.systemui";
            }

            Object focusedApp = getField(displayContent, "mFocusedApp");
            if (focusedApp == null) {
                focusedApp = callMethod(displayContent, "topRunningActivity");
            }
            if (focusedApp == null) {
                focusedApp = callMethod(displayArea, "topRunningActivity");
            }

            long now = SystemClock.uptimeMillis();
            if (focusedApp != null) {
                // 动态识别当前默认桌面（兼容 One UI Home 与任意第三方桌面）
                if (excludeHomeLauncher && Boolean.TRUE.equals(callMethod(focusedApp, "isActivityTypeHome"))) {
                    sLastFocusedPkg = HOME_SENTINEL;
                    sLastFocusedTimeMs = now;
                    return HOME_SENTINEL;
                }
                String pkg = extractPackageName(focusedApp);
                if (pkg != null) {
                    sLastFocusedPkg = pkg;
                    sLastFocusedTimeMs = now;
                    return pkg;
                }
            }

            // 转场瞬间 mFocusedApp 短暂为 null，在超时窗口内复用最近一次有效焦点防止横屏闪回竖屏
            String lastPkg = sLastFocusedPkg;
            if (lastPkg != null && (now - sLastFocusedTimeMs) <= FOCUS_FALLBACK_TIMEOUT_MS) {
                return lastPkg;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String extractPackageName(Object activityRecord) {
        Object pkg = getField(activityRecord, "packageName");
        if (pkg instanceof String) {
            return (String) pkg;
        }
        Object component = getField(activityRecord, "mActivityComponent");
        if (component instanceof ComponentName) {
            return ((ComponentName) component).getPackageName();
        }
        return null;
    }
}
