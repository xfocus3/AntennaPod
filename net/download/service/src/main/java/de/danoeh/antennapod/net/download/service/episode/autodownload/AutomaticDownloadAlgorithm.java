package de.danoeh.antennapod.net.download.service.episode.autodownload;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.util.Log;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import de.danoeh.antennapod.model.feed.FeedItem;
import de.danoeh.antennapod.model.feed.FeedPreferences;
import de.danoeh.antennapod.net.download.serviceinterface.DownloadServiceInterface;
import de.danoeh.antennapod.storage.database.DBReader;
import de.danoeh.antennapod.storage.preferences.UserPreferences;
import de.danoeh.antennapod.net.common.NetworkUtils;

/**
 * Implements the automatic download algorithm used by AntennaPod. This class assumes that
 * the client uses the {@link EpisodeCleanupAlgorithm}.
 */
public class AutomaticDownloadAlgorithm {
    private static final String TAG = "DownloadAlgorithm";
    private static final int PAGE_SIZE = 50;

    /**
     * Looks for undownloaded episodes in the queue or list of new items and request a download if
     * 1. Network is available
     * 2. The device is charging or the user allows auto download on battery
     * 3. There is free space in the episode cache
     * This method is executed on an internal single thread executor.
     *
     * @param context  Used for accessing the DB.
     * @return A Runnable that will be submitted to an ExecutorService.
     */
    public Runnable autoDownloadUndownloadedItems(final Context context) {
        return () -> {

            // true if we should auto download based on network status
            boolean networkShouldAutoDl = NetworkUtils.isAutoDownloadAllowed();

            // true if we should auto download based on power status
            boolean powerShouldAutoDl = deviceCharging(context) || UserPreferences.isEnableAutodownloadOnBattery();

            // we should only auto download if both network AND power are happy
            if (networkShouldAutoDl && powerShouldAutoDl) {

                Log.d(TAG, "Performing auto-dl of undownloaded episodes");

                Set<String> active = DownloadServiceInterface.get().getActiveDownloadUrls(context);
                if (active == null) {
                    return;
                }
                List<String> downloaded = DBReader.getDownloadedEpisodeUrls();
                Set<String> requested = new HashSet<>(downloaded);
                requested.addAll(active);
                int limit = UserPreferences.getEpisodeCacheSize();
                int remaining = limit == UserPreferences.EPISODE_CACHE_SIZE_UNLIMITED
                        ? Integer.MAX_VALUE : limit - countPending(active, downloaded);
                if (remaining <= 0) {
                    return;
                }
                boolean globalAutoDownloadEnabled = UserPreferences.isEnableAutodownloadGlobal();
                boolean autoDownloadQueueEnabled = UserPreferences.isEnableAutodownloadQueue();
                final List<FeedItem> candidates = new ArrayList<>();

                // filter items that are not auto downloadable
                for (int offset = 0; candidates.size() < remaining; offset += PAGE_SIZE) {
                    List<FeedItem> page = DBReader.getAutoDownloadCandidates(
                            globalAutoDownloadEnabled, autoDownloadQueueEnabled, offset, PAGE_SIZE);
                    for (FeedItem item : page) {
                        FeedPreferences feedPrefs = item.getFeed().getPreferences();
                        boolean queued = autoDownloadQueueEnabled && item.isTagged(FeedItem.TAG_QUEUE);
                        if ((queued || feedPrefs.getFilter().shouldAutoDownload(item))
                                && requested.add(item.getMedia().getDownloadUrl())) {
                            candidates.add(item);
                            if (candidates.size() == remaining) {
                                break;
                            }
                        }
                    }
                    if (page.size() < PAGE_SIZE) {
                        break;
                    }
                }

                int episodeSpaceLeft = Math.min(remaining, candidates.size());
                if (limit != UserPreferences.EPISODE_CACHE_SIZE_UNLIMITED && episodeSpaceLeft > 0) {
                    int available = remaining - downloaded.size();
                    if (available < episodeSpaceLeft) {
                        EpisodeCleanupAlgorithmFactory.build().performCleanup(context, episodeSpaceLeft - available);
                        List<String> afterCleanup = DBReader.getDownloadedEpisodeUrls();
                        available = limit - countPending(active, afterCleanup) - afterCleanup.size();
                    }
                    episodeSpaceLeft = Math.min(episodeSpaceLeft, Math.max(0, available));
                }

                List<FeedItem> itemsToDownload = candidates.subList(0, episodeSpaceLeft);
                if (!itemsToDownload.isEmpty()) {
                    Log.d(TAG, "Enqueueing " + itemsToDownload.size() + " items for download");

                    DownloadServiceInterface.get().downloadAll(context, itemsToDownload);
                }
            }
        };
    }

    private static int countPending(Set<String> active, List<String> downloaded) {
        Set<String> pending = new HashSet<>(active);
        pending.removeAll(downloaded);
        return pending.size();
    }

    /**
     * @return true if the device is charging
     */
    public static boolean deviceCharging(Context context) {
        // from http://developer.android.com/training/monitoring-device-state/battery-monitoring.html
        IntentFilter intentFilter = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
        Intent batteryStatus = context.registerReceiver(null, intentFilter);

        int status = batteryStatus.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
        return (status == BatteryManager.BATTERY_STATUS_CHARGING
                || status == BatteryManager.BATTERY_STATUS_FULL);

    }
}
