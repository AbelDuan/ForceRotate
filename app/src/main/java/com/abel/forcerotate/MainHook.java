package com.abel.forcerotate;

import android.content.SharedPreferences;
import android.util.Log;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

/**
 * 强制所有应用忽略自身横竖屏声明，跟随设备物理方向。
 *
 * 原理：Activity 的屏幕方向最终来自 WindowContainer.mOverrideOrientation。
 * -2 = 未设置（向上递归），-1 = UNSPECIFIED（由系统/用户旋转设置决定），
 * 0/1/6/7/8... = 应用声明的固定方向。因此只要保证每个 ActivityRecord 的
 * override orientation 恒为 -1，WMS 就永远不会采用 manifest / setRequestedOrientation
 * 的固定值，旋转交给 DisplayRotation（传感器 + 用户自动旋转开关）。
 *
 * 全部通过反射操作 com.android.server.wm.*，编译期只依赖 android.jar。
 */
public final class MainHook extends XposedModule {

    private static final String TAG = "ForceRotate";
    private static final String PREFS = "forcerotate";

    /**
     * 目标 override orientation。
     * 默认 -1 = SCREEN_ORIENTATION_UNSPECIFIED：完全交给系统——
     * 系统开自动旋转就跟传感器，系统锁定方向就跟随锁定，与声明了 unspecified 的原生应用一致。
     */
    private volatile int mMode = ORIENTATION_UNSPECIFIED;
    private volatile String[] mExcluded = new String[0];
    private volatile boolean mVerbose = false;

    private static final int ORIENTATION_UNSPECIFIED = -1;

    private Class<?> mArCls;              // ActivityRecord
    private Class<?> mWcCls;              // WindowContainer
    private Field mInfoField;             // ActivityRecord.info
    private Field mPkgField;              // ActivityRecord.packageName
    private Field mScreenOrientationField; // ActivityInfo.screenOrientation
    private boolean mFieldWarned;

    // ---------------------------------------------------------------- 入口

    @Override
    public void onSystemServerStarting(XposedModuleInterface.SystemServerStartingParam param) {
        try {
            loadConfig();
            ClassLoader cl = param.getClassLoader();
            if (cl == null) cl = ClassLoader.getSystemClassLoader();
            install(cl);
        } catch (Throwable t) {
            Log.e(TAG, "system server hook failed", t);
        }
    }

    private void loadConfig() {
        try {
            SharedPreferences p = getRemotePreferences(PREFS);
            int mode = p.getInt("mode", ORIENTATION_UNSPECIFIED);
            mMode = mode;
            String ex = p.getString("exclude", "");
            if (ex != null && !ex.isEmpty()) {
                String[] parts = ex.split(",");
                String[] out = new String[parts.length];
                int n = 0;
                for (String s : parts) {
                    String t = s.trim();
                    if (!t.isEmpty()) out[n++] = t;
                }
                String[] trimmed = new String[n];
                System.arraycopy(out, 0, trimmed, 0, n);
                mExcluded = trimmed;
            }
            mVerbose = p.getBoolean("verbose", false);
            Log.i(TAG, "config mode=" + mMode + " exclude=" + mExcluded.length + " verbose=" + mVerbose);
        } catch (Throwable t) {
            Log.e(TAG, "loadConfig failed, using defaults", t);
        }
    }

    // ---------------------------------------------------------------- 安装 hook

    private void install(ClassLoader cl) throws Throwable {
        mArCls = Class.forName("com.android.server.wm.ActivityRecord", false, cl);
        mWcCls = Class.forName("com.android.server.wm.WindowContainer", false, cl);
        mInfoField = mArCls.getField("info");
        mPkgField = mArCls.getField("packageName");
        mScreenOrientationField = Class.forName("android.content.pm.ActivityInfo", false, cl)
                .getField("screenOrientation");

        int n = 0;

        // A. 每个新 ActivityRecord：把 info.screenOrientation 与 override 字段钉死
        for (Constructor<?> c : mArCls.getDeclaredConstructors()) {
            try {
                hook(c).setPriority(XposedInterface.PRIORITY_HIGHEST).setId("ar-ctor")
                        .intercept(chain -> {
                            Object r = chain.proceed();
                            forceRecord(chain.getThisObject());
                            return r;
                        });
                n++;
            } catch (Throwable t) {
                Log.e(TAG, "hook ctor failed: " + c, t);
            }
        }

        // B. setOverrideOrientation(int)：ActivityRecord 上任何写入都改成 mMode
        Method setOv = method(mWcCls, "setOverrideOrientation", "int");
        if (setOv != null) {
            hook(setOv).setPriority(XposedInterface.PRIORITY_HIGHEST).setId("wc-set-ov")
                    .intercept(chain -> {
                        Object self = chain.getThisObject();
                        if (isTargetRecord(self)) {
                            Object[] args = chain.getArgs().toArray();
                            args[0] = mMode;
                            return chain.proceed(args);
                        }
                        return chain.proceed();
                    });
            n++;
        }

        // C. getOverrideOrientation()：ActivityRecord 的读取恒为 mMode（防内部字段被其它路径改写）。
        //    该方法是方向计算热路径，命中目标时直接给值、不再执行原方法（原方法只读字段，无副作用）。
        Method getOv = method(mWcCls, "getOverrideOrientation");
        if (getOv != null) {
            hook(getOv).setPriority(XposedInterface.PRIORITY_HIGHEST).setId("wc-get-ov")
                    .intercept(chain -> {
                        if (isTargetRecord(chain.getThisObject())) {
                            return mMode;
                        }
                        return chain.proceed();
                    });
            n++;
        }

        // D. setOrientation(int, WindowContainer)：ActivityRecord 的入口参数改成 mMode
        Method setOr = method(mWcCls, "setOrientation", "int", "WindowContainer");
        if (setOr != null) {
            hook(setOr).setPriority(XposedInterface.PRIORITY_HIGHEST).setId("wc-set-or")
                    .intercept(chain -> {
                        Object self = chain.getThisObject();
                        if (isTargetRecord(self)) {
                            Object[] args = chain.getArgs().toArray();
                            args[0] = mMode;
                            return chain.proceed(args);
                        }
                        return chain.proceed();
                    });
            n++;
        }

        // E. ActivityRecord.setRequestedOrientation(int)：应用运行时请求一律改掉
        Method setReq = method(mArCls, "setRequestedOrientation", "int");
        if (setReq != null) {
            hook(setReq).setPriority(XposedInterface.PRIORITY_HIGHEST).setId("ar-set-req")
                    .intercept(chain -> {
                        Object self = chain.getThisObject();
                        if (isTargetRecord(self)) {
                            Object[] args = chain.getArgs().toArray();
                            args[0] = mMode;
                            return chain.proceed(args);
                        }
                        return chain.proceed();
                    });
            n++;
        }

        // F. ActivityTaskManagerService.setRequestedOrientation(IBinder, int)：Binder 入口
        try {
            Class<?> atm = Class.forName("com.android.server.wm.ActivityTaskManagerService", false, cl);
            Method m = method(atm, "setRequestedOrientation", "IBinder", "int");
            if (m != null) {
                hook(m).setPriority(XposedInterface.PRIORITY_HIGHEST).setId("atm-set-req")
                        .intercept(chain -> {
                            Object[] args = chain.getArgs().toArray();
                            args[1] = mMode;
                            return chain.proceed(args);
                        });
                n++;
            }
        } catch (Throwable t) {
            Log.e(TAG, "hook ATM failed", t);
        }

        Log.i(TAG, "installed hooks: " + n + " (mode=" + mMode + ")");
    }

    // ---------------------------------------------------------------- 具体处理

    private void forceRecord(Object record) {
        if (record == null) return;
        try {
            if (isExcluded(record)) return;
            Object info = mInfoField.get(record);
            if (info != null) {
                mScreenOrientationField.setInt(info, mMode);
            }
            setInt(record, "mOverrideOrientation", mMode);
            setInt(record, "mLastOrientation", mMode);
            if (mVerbose) Log.i(TAG, "forced " + record);
        } catch (Throwable t) {
            Log.e(TAG, "forceRecord failed", t);
        }
    }

    private void setInt(Object record, String field, int value) {
        try {
            Field f = mWcCls.getDeclaredField(field);
            f.setAccessible(true);
            f.setInt(record, value);
        } catch (Throwable t) {
            if (!mFieldWarned) {
                mFieldWarned = true;
                Log.w(TAG, "cannot write " + field + " on " + record.getClass().getName(), t);
            }
        }
    }

    /** 只处理 ActivityRecord 实例，并且不在排除列表里。 */
    private boolean isTargetRecord(Object self) {
        if (self == null || mArCls == null || !mArCls.isInstance(self)) return false;
        return !isExcluded(self);
    }

    private boolean isExcluded(Object record) {
        if (mExcluded.length == 0) return false;
        String pkg = packageOf(record);
        if (pkg == null) return false;
        for (String e : mExcluded) {
            if (e.equals(pkg) || (e.endsWith("*") && pkg.startsWith(e.substring(0, e.length() - 1)))) {
                return true;
            }
        }
        return false;
    }

    private String packageOf(Object record) {
        try {
            Object v = mPkgField.get(record);
            return v instanceof String ? (String) v : null;
        } catch (Throwable t) {
            return null;
        }
    }

    // ---------------------------------------------------------------- 反射工具

    private static Method method(Class<?> c, String name, String... paramSimpleNames) {
        for (Method m : c.getDeclaredMethods()) {
            if (!m.getName().equals(name)) continue;
            Class<?>[] ps = m.getParameterTypes();
            if (ps.length != paramSimpleNames.length) continue;
            boolean ok = true;
            for (int i = 0; i < ps.length; i++) {
                String simple = ps[i].isPrimitive() ? ps[i].getName() : ps[i].getSimpleName();
                if (!simple.equals(paramSimpleNames[i])) {
                    ok = false;
                    break;
                }
            }
            if (ok) return m;
        }
        return null;
    }
}
