package com.local.abouts23uhook;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.ContextWrapper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class MainHook implements IXposedHookLoadPackage {

    private static final String TAG = "AboutS23UHook";
    private static final String SETTINGS_PKG = "com.android.settings";
    private static final String ABOUT_ACTIVITY = "com.vivo.settings.deviceinfo.OriginDeviceSettingsActivity";
    private static final String CONFIG_FILE = "about_s23u.conf";

    private static final String[] STATIC_CONFIG_DIRS = new String[]{
            "/data/user/0/com.android.settings/files",
            "/data/user_de/0/com.android.settings/files",
            "/storage/emulated/0/Pictures",
            "/storage/emulated/0/Download"
    };

    // 默认 Galaxy S23 Ultra 美版无锁 (SM-S918U1) 纯 UI 展示参数
    private static final String DEFAULT_TITLE = "Galaxy S23 Ultra";
    private static final String DEFAULT_CPU = "第二代骁龙8移动平台（for Galaxy）";
    private static final String DEFAULT_ORIG_MODEL_CODE = "V2227A";
    private static final String DEFAULT_MODEL_CODE = "SM-S918U1";

    private static final AtomicBoolean HOOKED = new AtomicBoolean(false);
    private static final ThreadLocal<Boolean> IN_INTERNAL_CALL = new ThreadLocal<>();

    private static volatile boolean idsResolved = false;
    private static volatile int idPhoneTitle = 0;
    private static volatile int idDeviceName = 0;
    private static volatile int idCpuValue = 0;
    private static volatile int idRamValue = 0;
    private static volatile int idRamHolderValue = 0;
    private static volatile int idRamRowInline = 0;
    private static volatile int idRamRowHolder = 0;
    private static volatile int idMountValue = 0;
    private static volatile int idChipRow = 0;
    private static volatile int idChipValue = 0;
    private static volatile int idChipLabel = 0;

    private static volatile DisplayConfig cachedConfig = new DisplayConfig();

    private static final class DisplayConfig {
        String title = DEFAULT_TITLE;
        String deviceName = null;        // null 表示保持原设备名称
        String cpu = DEFAULT_CPU;
        String ram = null;               // null 表示恢复原 12+12 GB
        String storage = null;           // null 表示保持原 512 GB
        boolean forceSideBySideMemory = true;
        boolean hideChipRow = true;      // 默认删除自研芯片这一栏
        String chipValue = null;
        String chipLabel = null;
        String origModelCode = DEFAULT_ORIG_MODEL_CODE;
        String modelCode = DEFAULT_MODEL_CODE;
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (lpparam == null || !SETTINGS_PKG.equals(lpparam.packageName)) {
            return;
        }
        if (!HOOKED.compareAndSet(false, true)) {
            return;
        }

        hookActivityResume();
        hookTextViewSetText();
        hookViewSetVisibility();

        XposedBridge.log(TAG + ": v1.2.1 active (S23U SM-S918U1 UI-only, side-by-side RAM, hide V2 chip) in "
                + lpparam.processName);
    }

    private void hookActivityResume() {
        try {
            XposedHelpers.findAndHookMethod(
                    Instrumentation.class,
                    "callActivityOnResume",
                    Activity.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            if (param.args == null || param.args.length == 0 || !(param.args[0] instanceof Activity)) {
                                return;
                            }
                            final Activity act = (Activity) param.args[0];
                            ensureIdsResolved(act);
                            cachedConfig = loadConfig(act);
                            if (ABOUT_ACTIVITY.equals(act.getClass().getName())) {
                                scheduleApplyAbout(act);
                            } else {
                                scheduleApplyModelCode(act);
                            }
                        }
                    }
            );
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook Instrumentation.callActivityOnResume failed: " + t);
        }
    }

    private void hookTextViewSetText() {
        try {
            XposedHelpers.findAndHookMethod(
                    TextView.class,
                    "setText",
                    CharSequence.class,
                    TextView.BufferType.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (Boolean.TRUE.equals(IN_INTERNAL_CALL.get())) {
                                return;
                            }
                            if (!(param.thisObject instanceof TextView) || param.args == null || param.args.length == 0) {
                                return;
                            }
                            TextView tv = (TextView) param.thisObject;
                            DisplayConfig cfg = cachedConfig;

                            // 1. 拦截「版本信息」等子页中的型号代码 (V2227A -> SM-S918U1)
                            Object rawArg = param.args[0];
                            if (rawArg instanceof CharSequence && cfg.modelCode != null && cfg.origModelCode != null) {
                                String trimmed = rawArg.toString().trim();
                                if (cfg.origModelCode.equalsIgnoreCase(trimmed)) {
                                    param.args[0] = cfg.modelCode;
                                    return;
                                }
                            }

                            // 2. 拦截「关于手机」主页面指定控件文本
                            int viewId = tv.getId();
                            if (viewId == View.NO_ID) {
                                return;
                            }
                            if (!idsResolved) {
                                ensureIdsResolved(tv.getContext());
                            }
                            if (!isTrackedTextId(viewId)) {
                                return;
                            }
                            Activity host = findActivity(tv.getContext());
                            if (host == null || !ABOUT_ACTIVITY.equals(host.getClass().getName())) {
                                return;
                            }
                            String replacement = resolveAboutText(viewId, cfg);
                            if (replacement != null) {
                                param.args[0] = replacement;
                            }
                        }
                    }
            );
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook TextView.setText failed: " + t);
        }
    }

    private void hookViewSetVisibility() {
        try {
            XposedHelpers.findAndHookMethod(
                    View.class,
                    "setVisibility",
                    int.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (Boolean.TRUE.equals(IN_INTERNAL_CALL.get())) {
                                return;
                            }
                            if (!(param.thisObject instanceof View) || param.args == null || param.args.length == 0) {
                                return;
                            }
                            View v = (View) param.thisObject;
                            int viewId = v.getId();
                            if (viewId == View.NO_ID || !idsResolved) {
                                return;
                            }
                            boolean isChip = (idChipRow != 0 && viewId == idChipRow);
                            boolean isRamInline = (idRamRowInline != 0 && viewId == idRamRowInline);
                            boolean isRamHolder = (idRamRowHolder != 0 && viewId == idRamRowHolder);
                            if (!isChip && !isRamInline && !isRamHolder) {
                                return;
                            }
                            Activity host = findActivity(v.getContext());
                            if (host == null || !ABOUT_ACTIVITY.equals(host.getClass().getName())) {
                                return;
                            }
                            DisplayConfig cfg = cachedConfig;
                            if (isChip && cfg.hideChipRow) {
                                param.args[0] = View.GONE;
                            } else if (isRamInline && cfg.forceSideBySideMemory) {
                                param.args[0] = View.VISIBLE;
                            } else if (isRamHolder && cfg.forceSideBySideMemory) {
                                param.args[0] = View.GONE;
                            }
                        }
                    }
            );
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook View.setVisibility failed: " + t);
        }
    }

    private static void ensureIdsResolved(Context ctx) {
        if (idsResolved || ctx == null) {
            return;
        }
        try {
            idPhoneTitle = ctx.getResources().getIdentifier("tv_origin_phone_title", "id", SETTINGS_PKG);
            idDeviceName = ctx.getResources().getIdentifier("tv_device_name", "id", SETTINGS_PKG);
            idCpuValue = ctx.getResources().getIdentifier("tv_origin_phone_cpu_value", "id", SETTINGS_PKG);
            idRamValue = ctx.getResources().getIdentifier("tv_origin_phone_running_ram_value", "id", SETTINGS_PKG);
            idRamHolderValue = ctx.getResources().getIdentifier("tv_origin_phone_running_ram_value_holder", "id", SETTINGS_PKG);
            idRamRowInline = ctx.getResources().getIdentifier("ll_origin_phone_running_ram_value", "id", SETTINGS_PKG);
            idRamRowHolder = ctx.getResources().getIdentifier("ll_origin_phone_running_ram_holder", "id", SETTINGS_PKG);
            idMountValue = ctx.getResources().getIdentifier("tv_origin_phone_mount_value", "id", SETTINGS_PKG);
            idChipRow = ctx.getResources().getIdentifier("ll_origin_phone_v1", "id", SETTINGS_PKG);
            idChipValue = ctx.getResources().getIdentifier("tv_origin_phone_chip_v1", "id", SETTINGS_PKG);
            idChipLabel = ctx.getResources().getIdentifier("tv_origin_phone_chip", "id", SETTINGS_PKG);
            if (idPhoneTitle != 0 || idCpuValue != 0) {
                idsResolved = true;
            }
        } catch (Throwable ignored) {
        }
    }

    private static boolean isTrackedTextId(int viewId) {
        return (idPhoneTitle != 0 && viewId == idPhoneTitle)
                || (idDeviceName != 0 && viewId == idDeviceName)
                || (idCpuValue != 0 && viewId == idCpuValue)
                || (idRamValue != 0 && viewId == idRamValue)
                || (idRamHolderValue != 0 && viewId == idRamHolderValue)
                || (idMountValue != 0 && viewId == idMountValue)
                || (idChipValue != 0 && viewId == idChipValue)
                || (idChipLabel != 0 && viewId == idChipLabel);
    }

    private static String resolveAboutText(int viewId, DisplayConfig cfg) {
        if (idPhoneTitle != 0 && viewId == idPhoneTitle) {
            return cfg.title;
        }
        if (idDeviceName != 0 && viewId == idDeviceName) {
            return cfg.deviceName;
        }
        if (idCpuValue != 0 && viewId == idCpuValue) {
            return cfg.cpu;
        }
        if ((idRamValue != 0 && viewId == idRamValue) || (idRamHolderValue != 0 && viewId == idRamHolderValue)) {
            return cfg.ram;
        }
        if (idMountValue != 0 && viewId == idMountValue) {
            return cfg.storage;
        }
        if (idChipValue != 0 && viewId == idChipValue) {
            return cfg.chipValue;
        }
        if (idChipLabel != 0 && viewId == idChipLabel) {
            return cfg.chipLabel;
        }
        return null;
    }

    private static Activity findActivity(Context ctx) {
        Context cur = ctx;
        int depth = 0;
        while (cur instanceof ContextWrapper && depth < 12) {
            if (cur instanceof Activity) {
                return (Activity) cur;
            }
            cur = ((ContextWrapper) cur).getBaseContext();
            depth++;
        }
        return (cur instanceof Activity) ? (Activity) cur : null;
    }

    private static void scheduleApplyAbout(final Activity act) {
        View decor = act.getWindow() != null ? act.getWindow().getDecorView() : null;
        if (decor == null) {
            applyToAboutActivity(act);
            return;
        }
        Runnable task = new Runnable() {
            @Override
            public void run() {
                if (!act.isFinishing() && !act.isDestroyed()) {
                    applyToAboutActivity(act);
                }
            }
        };
        decor.post(task);
        decor.postDelayed(task, 180L);
        decor.postDelayed(task, 450L);
    }

    private static void applyToAboutActivity(Activity act) {
        try {
            ensureIdsResolved(act);
            DisplayConfig cfg = cachedConfig;

            IN_INTERNAL_CALL.set(Boolean.TRUE);
            try {
                applyTextById(act, idPhoneTitle, cfg.title);
                applyTextById(act, idDeviceName, cfg.deviceName);
                applyTextById(act, idCpuValue, cfg.cpu);
                applyTextById(act, idRamValue, cfg.ram);
                applyTextById(act, idRamHolderValue, cfg.ram);
                applyTextById(act, idMountValue, cfg.storage);

                // 强制恢复「运行内存(左) + 手机存储(右)」并排显示
                if (cfg.forceSideBySideMemory) {
                    if (idRamRowInline != 0) {
                        View ramInline = act.findViewById(idRamRowInline);
                        if (ramInline != null && ramInline.getVisibility() != View.VISIBLE) {
                            ramInline.setVisibility(View.VISIBLE);
                        }
                    }
                    if (idRamRowHolder != 0) {
                        View ramHolder = act.findViewById(idRamRowHolder);
                        if (ramHolder != null && ramHolder.getVisibility() != View.GONE) {
                            ramHolder.setVisibility(View.GONE);
                        }
                    }
                }

                // 删除/隐藏「自研芯片V2」这一栏
                if (idChipRow != 0) {
                    View chipRow = act.findViewById(idChipRow);
                    if (chipRow != null) {
                        if (cfg.hideChipRow) {
                            if (chipRow.getVisibility() != View.GONE) {
                                chipRow.setVisibility(View.GONE);
                            }
                        } else {
                            chipRow.setVisibility(View.VISIBLE);
                            applyTextById(act, idChipValue, cfg.chipValue);
                            applyTextById(act, idChipLabel, cfg.chipLabel);
                        }
                    }
                }
            } finally {
                IN_INTERNAL_CALL.set(Boolean.FALSE);
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": applyToAboutActivity failed: " + t);
        }
    }

    private static void scheduleApplyModelCode(final Activity act) {
        View decor = act.getWindow() != null ? act.getWindow().getDecorView() : null;
        if (decor == null) {
            return;
        }
        Runnable task = new Runnable() {
            @Override
            public void run() {
                if (!act.isFinishing() && !act.isDestroyed()) {
                    applyModelCodeInTree(act);
                }
            }
        };
        decor.post(task);
        decor.postDelayed(task, 180L);
        decor.postDelayed(task, 450L);
    }

    private static void applyModelCodeInTree(Activity act) {
        DisplayConfig cfg = cachedConfig;
        if (cfg.modelCode == null || cfg.modelCode.isEmpty()) {
            return;
        }
        View decor = act.getWindow() != null ? act.getWindow().getDecorView() : null;
        if (decor == null) {
            return;
        }
        IN_INTERNAL_CALL.set(Boolean.TRUE);
        try {
            replaceModelCodeRecursive(decor, cfg);
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": applyModelCodeInTree failed: " + t);
        } finally {
            IN_INTERNAL_CALL.set(Boolean.FALSE);
        }
    }

    private static void replaceModelCodeRecursive(View node, DisplayConfig cfg) {
        if (node == null) {
            return;
        }
        if (node instanceof TextView) {
            TextView tv = (TextView) node;
            CharSequence cs = tv.getText();
            if (cs != null) {
                String trimmed = cs.toString().trim();
                if (cfg.origModelCode != null && cfg.origModelCode.equalsIgnoreCase(trimmed)) {
                    tv.setText(cfg.modelCode);
                    return;
                }
            }
            return;
        }
        if (node instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) node;
            // 识别「版本信息」中「型号代码」所在行，将同行右侧值文本替换为 SM-S918U1
            List<TextView> directOrNearTexts = new ArrayList<>();
            boolean hasModelCodeLabel = false;
            int childCount = vg.getChildCount();
            for (int i = 0; i < childCount; i++) {
                View c = vg.getChildAt(i);
                if (c instanceof TextView) {
                    TextView ctv = (TextView) c;
                    CharSequence cs = ctv.getText();
                    String s = cs != null ? cs.toString().trim() : "";
                    if ("型号代码".equals(s)) {
                        hasModelCodeLabel = true;
                    } else if (!s.isEmpty()) {
                        directOrNearTexts.add(ctv);
                    }
                }
            }
            if (hasModelCodeLabel && directOrNearTexts.size() == 1) {
                TextView valTv = directOrNearTexts.get(0);
                if (!cfg.modelCode.contentEquals(valTv.getText())) {
                    valTv.setText(cfg.modelCode);
                }
                return;
            }
            for (int i = 0; i < childCount; i++) {
                replaceModelCodeRecursive(vg.getChildAt(i), cfg);
            }
        }
    }

    private static void applyTextById(Activity act, int viewId, String text) {
        if (viewId == 0 || text == null) {
            return;
        }
        View v = act.findViewById(viewId);
        if (v instanceof TextView) {
            TextView tv = (TextView) v;
            CharSequence current = tv.getText();
            if (current == null || !text.contentEquals(current)) {
                tv.setText(text);
            }
        }
    }

    private static List<File> collectConfigDirs(Context ctx) {
        Set<String> seen = new LinkedHashSet<>();
        List<File> dirs = new ArrayList<>();
        if (ctx != null) {
            try {
                File f = ctx.getFilesDir();
                if (f != null && seen.add(f.getAbsolutePath())) {
                    dirs.add(f);
                }
            } catch (Throwable ignored) {
            }
            try {
                Context deCtx = ctx.createDeviceProtectedStorageContext();
                File f = deCtx != null ? deCtx.getFilesDir() : null;
                if (f != null && seen.add(f.getAbsolutePath())) {
                    dirs.add(f);
                }
            } catch (Throwable ignored) {
            }
        }
        for (String p : STATIC_CONFIG_DIRS) {
            if (seen.add(p)) {
                dirs.add(new File(p));
            }
        }
        return dirs;
    }

    private static DisplayConfig loadConfig(Context ctx) {
        DisplayConfig cfg = new DisplayConfig();
        File found = null;
        for (File dir : collectConfigDirs(ctx)) {
            File candidate = new File(dir, CONFIG_FILE);
            if (candidate.isFile() && candidate.canRead() && candidate.length() > 0L) {
                found = candidate;
                break;
            }
        }
        if (found == null) {
            return cfg;
        }

        Map<String, String> map = new HashMap<>();
        BufferedReader br = null;
        try {
            br = new BufferedReader(new InputStreamReader(new FileInputStream(found), StandardCharsets.UTF_8));
            String line;
            while ((line = br.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    continue;
                }
                int eq = trimmed.indexOf('=');
                if (eq > 0) {
                    String k = trimmed.substring(0, eq).trim();
                    String v = trimmed.substring(eq + 1).trim();
                    map.put(k, v);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (br != null) {
                try {
                    br.close();
                } catch (Throwable ignored) {
                }
            }
        }

        if (map.containsKey("title") && !map.get("title").isEmpty()) {
            cfg.title = map.get("title");
        }
        if (map.containsKey("device_name") && !map.get("device_name").isEmpty()) {
            cfg.deviceName = map.get("device_name");
        }
        if (map.containsKey("cpu") && !map.get("cpu").isEmpty()) {
            cfg.cpu = map.get("cpu");
        }
        if (map.containsKey("ram") && !map.get("ram").isEmpty()) {
            cfg.ram = map.get("ram");
        }
        if (map.containsKey("storage") && !map.get("storage").isEmpty()) {
            cfg.storage = map.get("storage");
        }
        if (map.containsKey("force_side_by_side_memory")) {
            cfg.forceSideBySideMemory = "true".equalsIgnoreCase(map.get("force_side_by_side_memory"))
                    || "1".equals(map.get("force_side_by_side_memory"));
        }
        if (map.containsKey("hide_chip_row")) {
            cfg.hideChipRow = "true".equalsIgnoreCase(map.get("hide_chip_row"))
                    || "1".equals(map.get("hide_chip_row"));
        }
        if (map.containsKey("chip_value") && !map.get("chip_value").isEmpty()) {
            cfg.chipValue = map.get("chip_value");
        }
        if (map.containsKey("chip_label") && !map.get("chip_label").isEmpty()) {
            cfg.chipLabel = map.get("chip_label");
        }
        if (map.containsKey("orig_model_code") && !map.get("orig_model_code").isEmpty()) {
            cfg.origModelCode = map.get("orig_model_code");
        }
        if (map.containsKey("model_code") && !map.get("model_code").isEmpty()) {
            cfg.modelCode = map.get("model_code");
        }
        return cfg;
    }
}
