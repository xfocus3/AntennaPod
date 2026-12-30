package de.danoeh.antennapod.net.download.service.episode.autodownload;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.util.Log;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

import de.danoeh.antennapod.model.feed.FeedItem;
import de.danoeh.antennapod.model.feed.FeedItemFilter;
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
    private static final int ARCHIVE_PAGE_SIZE = 50;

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

                boolean globalAutoDownloadEnabled = UserPreferences.isEnableAutodownloadGlobal();
                boolean autoDownloadQueueEnabled = UserPreferences.isEnableAutodownloadQueue();
                final List<FeedItem> newItems = DBReader.getAutoDownloadCandidates(
                        globalAutoDownloadEnabled, autoDownloadQueueEnabled);
                final List<FeedItem> candidates = new ArrayList<>();

                for (FeedItem newItem : newItems) {
                    FeedPreferences feedPrefs = newItem.getFeed().getPreferences();
                    boolean shouldAdd = (autoDownloadQueueEnabled && newItem.isTagged(FeedItem.TAG_QUEUE))
                            || (feedPrefs.isAutoDownload(globalAutoDownloadEnabled)
                            && feedPrefs.getFilter().shouldAutoDownload(newItem));
                    if (shouldAdd) {
                        candidates.add(newItem);
                    }
                }

                // filter items that are not auto downloadable
                Set<String> active = DownloadServiceInterface.get().getActiveDownloadUrls(context);
                Set<String> requested = new HashSet<>(active);
                Iterator<FeedItem> it = candidates.iterator();
                while (it.hasNext()) {
                    FeedItem item = it.next();
                    if (!item.isAutoDownloadEnabled()
                            || item.isDownloaded()
                            || !item.hasMedia()
                            || item.getFeed().isLocalFeed()
                            || !requested.add(item.getMedia().getDownloadUrl())) {
                        it.remove();
                    }
                }

                int limit = UserPreferences.getEpisodeCacheSize();
                int maxRequests = limit == UserPreferences.EPISODE_CACHE_SIZE_UNLIMITED
                        ? Integer.MAX_VALUE : limit - active.size();
                if (candidates.size() < maxRequests) {
                    addOldestEpisodes(candidates, requested, globalAutoDownloadEnabled, maxRequests);
                }
                int episodeSpaceLeft = candidates.size();
                if (limit != UserPreferences.EPISODE_CACHE_SIZE_UNLIMITED && !candidates.isEmpty()) {
                    int downloaded = DBReader.getTotalEpisodeCount(new FeedItemFilter(FeedItemFilter.DOWNLOADED));
                    if (active.size() >= limit) {
                        return;
                    }
                    int needed = Math.min(limit, active.size() + candidates.size());
                    int deleted = EpisodeCleanupAlgorithmFactory.build().makeRoomForEpisodes(context, needed);
                    int available = Math.max(0, limit - active.size() - downloaded + deleted);
                    episodeSpaceLeft = Math.min(available, candidates.size());
                }

                List<FeedItem> itemsToDownload = candidates.subList(0, episodeSpaceLeft);
                if (!itemsToDownload.isEmpty()) {
                    Log.d(TAG, "Enqueueing " + itemsToDownload.size() + " items for download");

                    DownloadServiceInterface.get().downloadAll(context, itemsToDownload);
                }
            }
        };
    }

    private void addOldestEpisodes(List<FeedItem> candidates, Set<String> requested, boolean globalEnabled,
                                   int maxRequests) {
        for (int offset = 0; candidates.size() < maxRequests; offset += ARCHIVE_PAGE_SIZE) {
            List<FeedItem> page = DBReader.getOldestAutoDownloadCandidates(globalEnabled, offset, ARCHIVE_PAGE_SIZE);
            for (FeedItem item : page) {
                if (item.getFeed().getPreferences().getFilter().shouldAutoDownload(item)
                        && requested.add(item.getMedia().getDownloadUrl())) {
                    candidates.add(item);
                    if (candidates.size() == maxRequests) {
                        return;
                    }
                }
            }
            if (page.size() < ARCHIVE_PAGE_SIZE) {
                return;
            }
        }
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
