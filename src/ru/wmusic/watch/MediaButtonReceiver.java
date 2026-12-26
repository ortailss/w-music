package ru.wmusic.watch;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.view.KeyEvent;

/**
 * Manifest-registered MEDIA_BUTTON receiver so Bluetooth headphone Play/Pause/Next/Prev
 * wakes PlayerService cleanly even after HarmonyOS freezes the paused process (zero idle battery cost).
 */
public final class MediaButtonReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !Intent.ACTION_MEDIA_BUTTON.equals(intent.getAction())) return;
        KeyEvent ev = intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
        if (ev == null || ev.getAction() != KeyEvent.ACTION_DOWN) return;

        int code = ev.getKeyCode();
        String action;
        switch (code) {
            case KeyEvent.KEYCODE_MEDIA_PLAY:
                action = PlayerService.ACTION_PLAY;
                break;
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
                action = PlayerService.ACTION_PAUSE;
                break;
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_HEADSETHOOK:
                action = PlayerService.ACTION_TOGGLE;
                break;
            case KeyEvent.KEYCODE_MEDIA_NEXT:
                action = PlayerService.ACTION_NEXT;
                break;
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS:
                action = PlayerService.ACTION_PREV;
                break;
            default:
                return;
        }
        DiagLog.init(context);
        DiagLog.i("BTN", "MediaButtonReceiver keyCode=" + code + " -> " + action);
        Intent svc = new Intent(context, PlayerService.class);
        svc.setAction(action);
        try {
            context.startForegroundService(svc);
        } catch (Throwable t) {
            try {
                context.startService(svc);
            } catch (Throwable ignored) {}
        }
    }
}
