package com.weihe.unlockrotation;

import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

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

    // 排除的系统组件：交还三星原生控制中心（桌面、锁屏、通话、相机）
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
                                // 系统本身已允许则放行
                                if (Boolean.TRUE.equals(result)) {
                                    return result;
                                }
                                String focusedPkg = getFocusedPackageName(chain.getThisObject());
                                // 无法识别焦点应用或属于排除列表时保持原值 false
                                if (focusedPkg == null || EXCLUDED_PACKAGES.contains(focusedPkg)) {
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
            log(Log.INFO, TAG, "Hooked " + METHOD + " (count=" + count + ")");
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "Hook Error: " + t.getMessage(), t);
        }
    }

    /** 反射替代 XposedHelpers.getObjectField：字段可能在父类中。 */
    private static Object getField(Object obj, String name) {
        if (obj == null) {
            return null;
        }
        Class<?> clazz = obj.getClass();
        while (clazz != null) {
            try {
                Field field = clazz.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(obj);
            } catch (NoSuchFieldException e) {
                clazz = clazz.getSuperclass();
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    /** 反射替代 XposedHelpers.callMethod（无参）：方法可能在父类中。 */
    private static Object callMethod(Object obj, String name) {
        if (obj == null) {
            return null;
        }
        Class<?> clazz = obj.getClass();
        while (clazz != null) {
            try {
                Method method = clazz.getDeclaredMethod(name);
                method.setAccessible(true);
                return method.invoke(obj);
            } catch (NoSuchMethodException e) {
                clazz = clazz.getSuperclass();
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    /** 从 DisplayArea 找到当前焦点应用包名；锁屏界面返回 systemui 以放行。 */
    private static String getFocusedPackageName(Object displayArea) {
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
                return "com.android.systemui";
            }

            Object focusedApp = getField(displayContent, "mFocusedApp");
            if (focusedApp == null) {
                focusedApp = callMethod(displayContent, "topRunningActivity");
            }
            if (focusedApp != null) {
                Object pkg = getField(focusedApp, "packageName");
                return pkg instanceof String ? (String) pkg : null;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }
}
