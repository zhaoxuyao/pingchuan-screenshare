package com.pingchuan.screenshare.core;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * 主机 JVM 测试入口：反射执行 ProtocolTests / DiscoveryTests / ServerTests 中所有
 * 「static void 无参」测试方法，逐项报告 PASS/FAIL。
 *
 * <p>用法：{@code java -Dpingchuan.core.approvalTimeoutMs=1000 -cp <classes> com.pingchuan.screenshare.core.CoreTests [group...]}
 * <br>group 可选 protocol / discovery / server；缺省全部。失败时退出码为 1。</p>
 */
public final class CoreTests {

    private CoreTests() {
    }

    public static void main(String[] args) {
        // 必须在 ReceiveServer 类初始化之前设置：审批超时缩短为 1s（生产默认 30s，不受影响）
        if (System.getProperty("pingchuan.core.approvalTimeoutMs") == null) {
            System.setProperty("pingchuan.core.approvalTimeoutMs", "1000");
        }

        List<String> selected = new ArrayList<>();
        if (args != null && args.length > 0) {
            selected.addAll(Arrays.asList(args));
        } else {
            selected.addAll(Arrays.asList("protocol", "discovery", "server"));
        }

        int passed = 0;
        int failed = 0;
        long allStart = System.currentTimeMillis();
        System.out.println("CoreTests start: approvalTimeoutMs=" + System.getProperty("pingchuan.core.approvalTimeoutMs")
                + ", java=" + System.getProperty("java.version"));
        for (String group : selected) {
            Class<?> cls = groupClass(group);
            if (cls == null) {
                System.out.println("[FAIL] " + group + " — 未知测试组（可选 protocol/discovery/server）");
                failed++;
                continue;
            }
            System.out.println("--- " + group + " (" + cls.getSimpleName() + ") ---");
            Method[] methods = cls.getDeclaredMethods();
            Arrays.sort(methods, new Comparator<Method>() {
                @Override
                public int compare(Method a, Method b) {
                    return a.getName().compareTo(b.getName());
                }
            });
            for (Method m : methods) {
                if (!Modifier.isStatic(m.getModifiers()) || Modifier.isPrivate(m.getModifiers())) {
                    continue;
                }
                if (m.getReturnType() != void.class || m.getParameterTypes().length != 0) {
                    continue;
                }
                if (m.getName().equals("runAll") || m.isSynthetic()) {
                    continue;
                }
                long t0 = System.currentTimeMillis();
                try {
                    m.setAccessible(true);
                    m.invoke(null);
                    passed++;
                    System.out.println("[PASS] " + group + "." + m.getName() + " (" + (System.currentTimeMillis() - t0) + " ms)");
                } catch (Throwable t) {
                    failed++;
                    Throwable cause = t.getCause() != null ? t.getCause() : t;
                    System.out.println("[FAIL] " + group + "." + m.getName() + " (" + (System.currentTimeMillis() - t0) + " ms)");
                    System.out.println("       " + cause);
                    StackTraceElement[] st = cause.getStackTrace();
                    for (int i = 0; i < Math.min(st.length, 8); i++) {
                        System.out.println("         at " + st[i]);
                    }
                }
            }
        }
        long allElapsed = System.currentTimeMillis() - allStart;
        System.out.println("==== CoreTests: " + passed + " passed, " + failed + " failed (" + allElapsed + " ms) ====");
        if (failed > 0) {
            System.exit(1);
        }
    }

    private static Class<?> groupClass(String group) {
        if ("protocol".equals(group)) {
            return ProtocolTests.class;
        }
        if ("discovery".equals(group)) {
            return DiscoveryTests.class;
        }
        if ("server".equals(group)) {
            return ServerTests.class;
        }
        return null;
    }
}
