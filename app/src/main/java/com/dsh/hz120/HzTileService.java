package com.dsh.hz120;

import android.app.PendingIntent;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

import rikka.shizuku.Shizuku;

/**
 * Quick Settings tile: tap to toggle, state reflects peak_refresh_rate.
 * A dead channel shows the tile as unavailable and every tap falls back to the
 * app instead of silently doing nothing.
 */
public class HzTileService extends TileService {

    private final Handler handler = new Handler(Looper.getMainLooper());

    @Override
    public void onStartListening() {
        super.onStartListening();
        Shell.init(this);
        refreshTile();
    }

    @Override
    public void onClick() {
        super.onClick();
        Shell.init(this);

        if (!Shizuku.pingBinder() || !Shell.hasPermission()) {
            openApp();
            return;
        }

        Shell.ensure(ready -> {
            if (!ready) {
                openApp();
                return;
            }
            new Thread(() -> {
                if (DisplayConfig.activeHz(this) > 0) {
                    DisplayConfig.clear(this);
                } else {
                    DisplayConfig.applyTarget(this, RateCatalog.oneTapRate(this));
                }
                handler.post(this::queryOnce);
            }).start();
        });
    }

    private void refreshTile() {
        Tile tile = getQsTile();
        if (tile == null) {
            return;
        }
        tile.setIcon(Icon.createWithResource(this, R.drawable.ic_hz_tile));
        tile.setLabel(getString(R.string.tile_label));

        if (!Shell.ready()) {
            tile.setState(Tile.STATE_INACTIVE);
            tile.setLabel(getString(R.string.tile_offline));
            tile.updateTile();
            if (Shizuku.pingBinder() && Shell.hasPermission()) {
                Shell.ensure(ready -> {
                    if (ready) {
                        handler.post(this::queryOnce);
                    } else {
                        handler.post(this::markOffline);
                    }
                });
            }
            return;
        }
        queryOnce();
    }

    /** Keeps the tile clickable: a STATE_UNAVAILABLE tile swallows taps entirely. */
    private void markOffline() {
        Tile tile = getQsTile();
        if (tile == null) {
            return;
        }
        tile.setState(Tile.STATE_INACTIVE);
        tile.setLabel(getString(R.string.tile_offline));
        tile.updateTile();
    }

    private void queryOnce() {
        new Thread(() -> {
            DisplayConfig.Snapshot snapshot = DisplayConfig.read();
            handler.post(() -> {
                Tile tile = getQsTile();
                if (tile == null) {
                    return;
                }
                if (snapshot == null) {
                    markOffline();
                    return;
                }
                boolean on = DisplayConfig.activeHz(this, snapshot) > 0;
                tile.setState(on ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
                tile.setLabel(getString(on ? R.string.tile_on : R.string.tile_off));
                tile.updateTile();
            });
        }).start();
    }

    private void openApp() {
        Intent intent = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (Build.VERSION.SDK_INT >= 34) {
            PendingIntent pending = PendingIntent.getActivity(this, 0, intent,
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            startActivityAndCollapse(pending);
        } else {
            startActivityAndCollapse(intent);
        }
    }
}
