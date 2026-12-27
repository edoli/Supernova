package com.supernova.agent;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Activity;
import android.app.Instrumentation;
import android.app.KeyguardManager;
import android.app.UiAutomation;
import android.os.Bundle;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityNodeInfo;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;

/**
 * Separate, local-only test. Start inside the approved room with the target in view.
 * Accept only matching title and message digests. Return timings, never content.
 * Each pass returns to the list and opens the same visible row. No typing or search.
 */
public final class TalkLookup extends Instrumentation {
    private static final String PKG = "com.kakao.talk";
    private String room, message;
    private int count;
    private UiAutomation ui;

    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        room = args.getString("room","");
        message = args.getString("message","");
        count = Integer.parseInt(args.getString("count","3"));
        start();
    }

    private static void require(boolean ok, String reason) {
        if (!ok) throw new IllegalStateException(reason);
    }

    static final class Access {
        final android.content.Context context;
        final UiAutomation ui;
        final String room, message;

        Access(android.content.Context context, UiAutomation ui, String room, String message) {
            this.context = context;
            this.ui = ui;
            this.room = room;
            this.message = message;
            AccessibilityServiceInfo info = ui.getServiceInfo();
            info.flags |= AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
                    | AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS;
            ui.setServiceInfo(info);
        }

        private static String digest(CharSequence text) throws Exception {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(text.toString().trim().getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b: bytes) hex.append(Integer.toHexString(256 + (b & 255)).substring(1));
            return hex.toString();
        }

        AccessibilityNodeInfo root() {
            require(!context.getSystemService(KeyguardManager.class).isKeyguardLocked()
                    && context.getSystemService(PowerManager.class).isInteractive(), "locked");
            AccessibilityNodeInfo root = ui.getRootInActiveWindow();
            if (root!=null) require(PKG.contentEquals(root.getPackageName()),"scope");
            return root;
        }

        List<AccessibilityNodeInfo> find(AccessibilityNodeInfo root, String id, String expected) throws Exception {
            List<AccessibilityNodeInfo> result = new ArrayList<>();
            if (root==null) return result;
            for (AccessibilityNodeInfo n : root.findAccessibilityNodeInfosByViewId(PKG+":id/"+id)) {
                if (!n.isVisibleToUser() || !PKG.contentEquals(n.getPackageName()) || n.isPassword()) continue;
                CharSequence label = n.getText();
                if (label==null || label.length()==0) label = n.getContentDescription();
                if (expected==null || (label!=null && expected.equals(digest(label)))) result.add(n);
            }
            return result;
        }

        boolean confirmed(AccessibilityNodeInfo r) throws Exception {
            return find(r,"toolbar_default_title_text",room).size()==1 && !find(r,"chat_log_recycler_list",null).isEmpty()
                    && !find(r,"message",message).isEmpty();
        }

        AccessibilityNodeInfo row() throws Exception {
            AccessibilityNodeInfo r = root();
            if (find(r,"chat_roomLayout",null).isEmpty()) return null;
            List<AccessibilityNodeInfo> matches = find(r,"name",room);
            require(matches.size()<=1,"ambiguous");
            if (matches.isEmpty()) return null;
            AccessibilityNodeInfo n = matches.get(0);
            for (int i=0; i<6 && n!=null; i++,n=n.getParent()) {
                if (n.isClickable()) {
                    require(n.isEnabled() && n.isVisibleToUser() && PKG.contentEquals(n.getPackageName())
                            && find(n,"name",null).size()==1 && find(n,"members_count",null).isEmpty(), "row");
                    return n;
                }
            }
            return null;
        }
    }

    @Override public void onStart() {
        Bundle out = new Bundle();
        StringBuilder log = new StringBuilder();
        int result = Activity.RESULT_CANCELED;
        try {
            require(count>=1 && count<=6 && room.matches("[0-9a-f]{64}") && message.matches("[0-9a-f]{64}"),"args");
            ui = getUiAutomation();
            Access access = new Access(getContext(),ui,room,message);
            SystemClock.sleep(300);
            for (int i=0; i<count; i++) {
                AccessibilityNodeInfo current = access.root();
                require(!access.find(current,"toolbar_default_title_text",null).isEmpty(),"no_title");
                require(access.find(current,"toolbar_default_title_text",room).size()==1,"other_room");
                require(!access.find(current,"chat_log_recycler_list",null).isEmpty(),"no_list");
                require(!access.find(current,"message",null).isEmpty(),"no_messages");
                require(access.confirmed(current),"other_message");
                long reset = SystemClock.elapsedRealtime();
                require(ui.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK),"back");
                while (access.row()==null) {
                    require(SystemClock.elapsedRealtime()-reset<4500,"list_missing");
                    SystemClock.sleep(30);
                }
                SystemClock.sleep(400);
                long start = SystemClock.elapsedRealtime();
                AccessibilityNodeInfo target = access.row();
                require(target!=null && target.refresh() && target.isClickable() && access.find(target,"name",room).size()==1,"stale");
                long selected = SystemClock.elapsedRealtime();
                require(target.performAction(AccessibilityNodeInfo.ACTION_CLICK),"click");
                while (!access.confirmed(access.root())) {
                    require(SystemClock.elapsedRealtime()-start<5000,"not_found");
                    SystemClock.sleep(25);
                }
                long done = SystemClock.elapsedRealtime();
                log.append("pass=").append(i+1).append(" selectMs=").append(selected-start)
                        .append(" confirmedMs=").append(done-start).append('\n');
                SystemClock.sleep(550);
            }
            log.append("verified");
            result = Activity.RESULT_OK;
        } catch (Exception e) {
            log.append("stopped=").append(e.getClass()==IllegalStateException.class
                    && e.getMessage()!=null && e.getMessage().matches("[a-z_]{1,24}") ? e.getMessage() : e.getClass().getSimpleName());
        }
        out.putString("stream",log.toString());
        finish(result,out);
    }
}
