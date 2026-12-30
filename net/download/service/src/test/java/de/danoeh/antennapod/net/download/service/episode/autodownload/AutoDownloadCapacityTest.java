package de.danoeh.antennapod.net.download.service.episode.autodownload;

import android.content.Context;
import androidx.preference.PreferenceManager;
import androidx.test.platform.app.InstrumentationRegistry;

import de.danoeh.antennapod.model.feed.Feed;
import de.danoeh.antennapod.model.feed.FeedFilter;
import de.danoeh.antennapod.model.feed.FeedItem;
import de.danoeh.antennapod.model.feed.FeedPreferences;
import de.danoeh.antennapod.model.feed.VolumeAdaptionSetting;
import de.danoeh.antennapod.net.common.NetworkUtils;
import de.danoeh.antennapod.net.download.serviceinterface.DownloadServiceInterface;
import de.danoeh.antennapod.net.download.serviceinterface.DownloadServiceInterfaceStub;
import de.danoeh.antennapod.storage.database.DBReader;
import de.danoeh.antennapod.storage.database.DBWriter;
import de.danoeh.antennapod.storage.database.PodDBAdapter;
import de.danoeh.antennapod.storage.preferences.UserPreferences;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.anyList;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@RunWith(RobolectricTestRunner.class)
public class AutoDownloadCapacityTest extends DbReaderTest.TestBase {
    private final Context context = InstrumentationRegistry.getInstrumentation().getContext();
    private final DownloadServiceInterface service = spy(new DownloadServiceInterfaceStub());

    @Test
    public void skipsSchedulingIfActiveDownloadsAreUnknown() {
        save(newFeed(2));
        when(service.getActiveDownloadUrls(context)).thenReturn(null);
        assertDownloads(2);
    }

    @Test
    public void reducingLimitBelowDownloadedCountDoesNotScheduleMore() {
        Feed feed = newFeed(3);
        feed.getItems().get(0).getMedia().setDownloaded(true, 1);
        feed.getItems().get(1).getMedia().setDownloaded(true, 1);
        save(feed);
        assertDownloads(1);
    }

    @Test
    public void newestFirstRespectsLimit() {
        Feed feed = newFeed(3);
        save(feed);
        assertDownloads(2, feed.getItems().get(2), feed.getItems().get(1));
    }

    @Test
    public void activeDownloadsConsumeOneSlotAndAreNotRequestedAgain() {
        Feed feed = newFeed(3);
        save(feed);
        when(service.getActiveDownloadUrls(context)).thenReturn(Set.of("url2"));
        assertDownloads(2, feed.getItems().get(1));
    }

    @Test
    public void completedDownloadStillRunningConsumesOnlyOneSlot() {
        Feed feed = newFeed(3);
        feed.getItems().get(2).getMedia().setDownloaded(true, 1);
        save(feed);
        when(service.getActiveDownloadUrls(context)).thenReturn(Set.of("url2"));
        assertDownloads(2, feed.getItems().get(1));
    }

    @Test
    public void skipsAnEnclosureAlreadyInTheCache() {
        Feed feed = newFeed(3);
        feed.getItems().get(1).getMedia().updateFromOther(feed.getItems().get(2).getMedia());
        feed.getItems().get(2).getMedia().setDownloaded(true, 1);
        save(feed);
        assertDownloads(2, feed.getItems().get(0));
    }

    @Test
    public void unlimitedCacheStillSkipsDuplicateUrls() {
        Feed feed = newFeed(3);
        feed.getItems().get(1).getMedia().updateFromOther(feed.getItems().get(2).getMedia());
        save(feed);
        assertDownloads(UserPreferences.EPISODE_CACHE_SIZE_UNLIMITED, feed.getItems().get(2), feed.getItems().get(0));
    }

    @Test
    public void oldestFirstPersistsPerPodcastAndIncludesUnplayedArchive() {
        Feed history = newFeed(3);
        history.getPreferences().setAutoDownloadOldestFirst(true);
        history.getItems().forEach(item -> item.setPlayed(false));
        history.getItems().get(2).setNew();
        save(history);
        Feed control = newFeed(5);
        control.getItems().forEach(item -> item.setPlayed(false));
        control.getItems().get(3).setNew();
        control.getItems().get(4).setNew();
        save(control);
        PodDBAdapter.tearDownTests();

        assertTrue(DBReader.getFeed(history.getId(), false, 0, 0).getPreferences().isAutoDownloadOldestFirst());
        assertFalse(DBReader.getFeed(control.getId(), false, 0, 0).getPreferences().isAutoDownloadOldestFirst());
        assertDownloads(4, control.getItems().get(4), control.getItems().get(3),
                history.getItems().get(0), history.getItems().get(1));
    }

    @Test
    public void oldestFirstSkipsDismissedPlayedDisabledAndActiveEpisodes() throws Exception {
        Feed feed = newFeed(6);
        feed.getPreferences().setAutoDownloadOldestFirst(true);
        List<FeedItem> items = feed.getItems();
        items.get(1).setPlayed(true);
        items.get(2).disableAutoDownload();
        items.get(4).setPlayed(false);
        save(feed);
        DBWriter.removeFromInbox(List.of(items.get(0))).get();
        when(service.getActiveDownloadUrls(context)).thenReturn(Set.of("url3"));
        assertDownloads(2, items.get(4));
    }

    @Test
    public void oldestFirstFiltersBeforeApplyingTheLimitAcrossPages() {
        Feed feed = newFeed(55);
        feed.getPreferences().setAutoDownloadOldestFirst(true);
        feed.getPreferences().setFilter(new FeedFilter("", "excluded", 60));
        List<FeedItem> items = feed.getItems();
        items.subList(0, 50).forEach(item -> item.setTitle("Excluded"));
        items.get(50).getMedia().setDuration(30000);
        items.get(51).getMedia().setDownloaded(true, 1);
        save(feed);
        assertDownloads(3, items.get(52), items.get(53));
    }

    @Test
    public void queuedEpisodesRespectOldestFirstWithOneFreeSlot() {
        Feed feed = newFeed(3);
        feed.getPreferences().setAutoDownloadOldestFirst(true);
        feed.getItems().forEach(item -> item.setPlayed(false));
        save(feed);
        PodDBAdapter adapter = PodDBAdapter.getInstance();
        adapter.open();
        adapter.setQueue(feed.getItems());
        adapter.close();
        PreferenceManager.getDefaultSharedPreferences(context).edit()
                .putBoolean(UserPreferences.PREF_AUTODL_QUEUE, true).commit();
        assertDownloads(1, feed.getItems().get(0));
    }

    @Test
    public void regularQueueKeepsItsOrderBeforeOldestFirstDownloads() {
        Feed regular = newFeed(5);
        regular.getItems().forEach(item -> item.setPlayed(false));
        save(regular);
        Feed history = newFeed(3);
        history.getPreferences().setAutoDownloadOldestFirst(true);
        history.getItems().forEach(item -> item.setPlayed(false));
        save(history);
        List<FeedItem> queued = regular.getItems();
        List<FeedItem> archive = history.getItems();
        PodDBAdapter adapter = PodDBAdapter.getInstance();
        adapter.open();
        adapter.setQueue(List.of(archive.get(2), queued.get(3), archive.get(0), queued.get(4)));
        adapter.close();
        PreferenceManager.getDefaultSharedPreferences(context).edit()
                .putBoolean(UserPreferences.PREF_AUTODL_QUEUE, true).commit();

        assertDownloads(4, queued.get(3), queued.get(4), archive.get(0), archive.get(1));
    }

    @Test
    public void oldestFirstBreaksDateTiesById() {
        Feed feed = newFeed(3);
        feed.getPreferences().setAutoDownloadOldestFirst(true);
        List<FeedItem> items = feed.getItems();
        items.get(1).setPubDate(items.get(0).getPubDate());
        save(feed);
        assertDownloads(2, items.get(0), items.get(1));
    }

    @Test
    public void oldestFirstDoesNotEnableDisabledFeed() {
        Feed feed = newFeed(2);
        feed.getPreferences().setAutoDownloadOldestFirst(true);
        feed.getPreferences().setAutoDownload(FeedPreferences.AutoDownloadSetting.DISABLED);
        save(feed);
        assertDownloads(UserPreferences.EPISODE_CACHE_SIZE_UNLIMITED);
    }

    private Feed newFeed(int size) {
        Feed feed = DbTestUtils.saveFeedlist(1, size, true).get(0);
        feed.setPreferences(new FeedPreferences(feed.getId(), FeedPreferences.AutoDownloadSetting.ENABLED,
                FeedPreferences.AutoDeleteAction.GLOBAL, VolumeAdaptionSetting.OFF,
                FeedPreferences.NewEpisodesAction.GLOBAL, null, null));
        feed.getItems().forEach(FeedItem::setNew);
        return feed;
    }

    private void save(Feed feed) {
        PodDBAdapter adapter = PodDBAdapter.getInstance();
        adapter.open();
        adapter.setCompleteFeed(feed);
        adapter.close();
    }

    private void assertDownloads(int size, FeedItem... expected) {
        PreferenceManager.getDefaultSharedPreferences(context).edit()
                .putBoolean(UserPreferences.PREF_AUTODL_GLOBAL, false)
                .putString(UserPreferences.PREF_EPISODE_CLEANUP, Integer.toString(UserPreferences.EPISODE_CLEANUP_NULL))
                .putString(UserPreferences.PREF_EPISODE_CACHE_SIZE, Integer.toString(size)).commit();
        DownloadServiceInterface previous = DownloadServiceInterface.get();
        DownloadServiceInterface.setImpl(service);
        try (var network = mockStatic(NetworkUtils.class);
                var power = mockStatic(AutomaticDownloadAlgorithm.class)) {
            network.when(NetworkUtils::isAutoDownloadAllowed).thenReturn(true);
            power.when(() -> AutomaticDownloadAlgorithm.deviceCharging(context)).thenReturn(true);
            new AutomaticDownloadAlgorithm().autoDownloadUndownloadedItems(context).run();
            verify(service, times(expected.length == 0 ? 0 : 1)).downloadAll(eq(context), anyList());
            if (expected.length > 0) {
                verify(service).downloadAll(context, List.of(expected));
            }
        } finally {
            DownloadServiceInterface.setImpl(previous);
        }
    }
}
