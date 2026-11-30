package com.weihe.unlockrotation;

import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam;
import io.github.libxposed.api.XposedModuleInterface.SystemServerStartingParam;

/**
 * 极简旋转解锁模块：
 * 当系统“自动旋转”开启时，对非排除应用动态启用 ignoreOrientationRequest 以解除竖屏锁定；
 * 当系统“自动旋转”关闭（锁定方向）时直接放行原值，不影响视频全屏与横屏游戏；
 * 同时排除桌面、锁屏、通话、相机，保留三星原生控制开关。
 */
public class MainHook extends XposedModule {
    private static final String TAG = "UnlockRotation";
    private static final String DISPLAY_AREA = "com.android.server.wm.DisplayArea";
    private static final String METHOD = "getIgnoreOrientationRequest";

    // 反射元数据二级缓存，消除高频查询时的父类遍历与 NoSuchField/MethodException 开销
    private static final Object NOT_FOUND = new Object();
    private static final ConcurrentHashMap<Class<?>, ConcurrentHashMap<String, Object>> FIELD_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Class<?>, ConcurrentHashMap<String, Object>> METHOD_CACHE = new ConcurrentHashMap<>();

    // 排除的 4 个核心系统组件：交还三星原生控制中心（相机、桌面、通话、锁屏/系统界面）
    private static final Set<String> EXCLUDED_PACKAGES = new HashSet<>(Arrays.asList(
            "com.sec.android.app.camera",
            "com.sec.android.app.launcher",
            "com.samsung.android.incallui",
            "com.android.systemui"
    ));

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        log(Log.INFO, TAG, "loaded in " + param.getProcessName()
                + ", framework " + getFrameworkName()
                + " (" + getFrameworkVersionCode() + "), API " + getApiVersion());
    }

    @Override
    public void onSystemServerStarting(SystemServerStartingParam param) {
        log(Log.INFO, TAG, "onSystemServerStarting");
        installHooks(param.getClassLoader());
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
                    deoptimize(method);
                    hook(method)
                            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .intercept(chain -> {
                                Object result = chain.proceed();
                                // 系统本身已允许则直接放行
                                if (Boolean.TRUE.equals(result)) {
                                    return result;
                                }
                                return shouldUnlockRotation(chain.getThisObject()) ? true : result;
                            });
                    count++;
                } catch (Throwable t) {
                    log(Log.ERROR, TAG, "hook " + method + " failed: " + t.getMessage());
                }
            }
            log(Log.INFO, TAG, "Hooked " + METHOD + " (count=" + count + ")");
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "Hook Error: " + t.getMessage(), t);
        }
    }

    /**
     * 判断当前是否应强制忽略应用固定方向请求：
     * 1. 若系统已关闭自动旋转（isRotationFrozen == true），返回 false，保持原状；
     * 2. 若处于锁屏或焦点应用属于 4 项系统排除组件，返回 false；
     * 3. 其余所有应用返回 true，允许随传感器自由旋转。
     */
    private static boolean shouldUnlockRotation(Object displayArea) {
        try {
            Object displayContent = getField(displayArea, "mDisplayContent");
            if (displayContent == null) {
                displayContent = callMethod(displayArea, "getDisplayContent");
            }
            if (displayContent == null) {
                return false;
            }

            // 系统旋转锁定开启（即关闭了“自动旋转”）时不介入，避免破坏横屏游戏与视频全屏按钮
            Object displayRotation = callMethod(displayContent, "getDisplayRotation");
            if (displayRotation == null) {
                displayRotation = getField(displayContent, "mDisplayRotation");
            }
            if (displayRotation != null && Boolean.TRUE.equals(callMethod(displayRotation, "isRotationFrozen"))) {
                return false;
            }

            // 锁屏界面放行，交由三星原生“锁定屏幕旋转”开关控制
            Object displayPolicy = callMethod(displayContent, "getDisplayPolicy");
            if (displayPolicy != null && Boolean.TRUE.equals(callMethod(displayPolicy, "isKeyguardShowing"))) {
                return false;
            }

            Object focusedApp = getField(displayContent, "mFocusedApp");
            if (focusedApp == null) {
                focusedApp = callMethod(displayContent, "topRunningActivity");
            }
            if (focusedApp == null) {
                return false;
            }

            Object pkg = getField(focusedApp, "packageName");
            if (!(pkg instanceof String)) {
                return false;
            }
            return !EXCLUDED_PACKAGES.contains((String) pkg);
        } catch (Throwable ignored) {
            return false;
        }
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
}
