package com.shenshang.lvxia;

import android.content.Context;

import org.robolectric.RuntimeEnvironment;

/** 老测试不需要反复点首次启动隐私弹窗时的测试辅助。 */
final class TestPrivacy {

    private TestPrivacy() {}

    static void accept() {
        RuntimeEnvironment.getApplication()
                .getSharedPreferences("privacy_consent", Context.MODE_PRIVATE)
                .edit().putBoolean("accepted", true).commit();
    }

    static void reset() {
        RuntimeEnvironment.getApplication()
                .getSharedPreferences("privacy_consent", Context.MODE_PRIVATE)
                .edit().clear().commit();
    }
}