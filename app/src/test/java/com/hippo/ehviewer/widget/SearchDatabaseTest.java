package com.hippo.ehviewer.widget;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.hippo.ehviewer.widget.SearchDatabase.HistoryEntry;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public class SearchDatabaseTest {

    @Test
    public void importIntoEmptyHistoryRestoresAllEntriesInChronologicalOrder() {
        List<HistoryEntry> imported = new ArrayList<>();
        // Simulate 83 search history records from old device (unordered input to ensure sorting)
        for (int i = 1; i <= 83; i++) {
            imported.add(new HistoryEntry("query_" + i, i * 1000L));
        }

        List<HistoryEntry> merged = SearchDatabase.mergeHistoryEntries(
                Collections.emptyList(), imported, SearchDatabase.MAX_HISTORY);

        assertEquals(83, merged.size());
        assertEquals("query_83", merged.get(0).query);
        assertEquals(83_000L, merged.get(0).date);
        assertEquals("query_1", merged.get(82).query);
        assertEquals(1_000L, merged.get(82).date);
        for (int i = 1; i < merged.size(); i++) {
            assertTrue(merged.get(i - 1).date >= merged.get(i).date);
        }
    }

    @Test
    public void mergeDeduplicatesAndKeepsNewestTimestamp() {
        List<HistoryEntry> existing = Arrays.asList(
                new HistoryEntry("female:glasses", 5000L),
                new HistoryEntry("language:chinese", 4000L),
                new HistoryEntry("artist:alpha", 1000L)
        );
        List<HistoryEntry> imported = Arrays.asList(
                new HistoryEntry("artist:alpha", 6000L),   // Newer in imported DB -> should move to top
                new HistoryEntry("female:glasses", 2000L), // Older in imported DB -> should keep 5000L
                new HistoryEntry("parody:touhou", 3000L)   // New entry from imported DB
        );

        List<HistoryEntry> merged = SearchDatabase.mergeHistoryEntries(
                existing, imported, SearchDatabase.MAX_HISTORY);

        assertEquals(4, merged.size());
        assertEquals("artist:alpha", merged.get(0).query);
        assertEquals(6000L, merged.get(0).date);
        assertEquals("female:glasses", merged.get(1).query);
        assertEquals(5000L, merged.get(1).date);
        assertEquals("language:chinese", merged.get(2).query);
        assertEquals(4000L, merged.get(2).date);
        assertEquals("parody:touhou", merged.get(3).query);
        assertEquals(3000L, merged.get(3).date);
    }

    @Test
    public void mergeTruncatesToMaxHistoryKeepingNewestEntries() {
        List<HistoryEntry> existing = new ArrayList<>();
        for (int i = 1; i <= 60; i++) {
            existing.add(new HistoryEntry("local_" + i, i * 100L));
        }
        List<HistoryEntry> imported = new ArrayList<>();
        for (int i = 1; i <= 80; i++) {
            imported.add(new HistoryEntry("backup_" + i, 6000L + i * 100L));
        }

        List<HistoryEntry> merged = SearchDatabase.mergeHistoryEntries(
                existing, imported, SearchDatabase.MAX_HISTORY);

        assertEquals(SearchDatabase.MAX_HISTORY, merged.size());
        // Newest should be backup_80 (14000L)
        assertEquals("backup_80", merged.get(0).query);
        assertEquals(14_000L, merged.get(0).date);
        // 100th entry should be local_41 (4100L), while local_1..local_40 are truncated
        assertEquals("local_41", merged.get(99).query);
        assertEquals(4100L, merged.get(99).date);
    }

    @Test
    public void mergeIgnoresNullAndBlankQueriesSafely() {
        List<HistoryEntry> imported = Arrays.asList(
                null,
                new HistoryEntry(null, 3000L),
                new HistoryEntry("", 2000L),
                new HistoryEntry("valid 'query' %_", 1500L)
        );

        List<HistoryEntry> merged = SearchDatabase.mergeHistoryEntries(null, imported, 10);

        assertEquals(1, merged.size());
        assertEquals("valid 'query' %_", merged.get(0).query);
        assertEquals(1500L, merged.get(0).date);
        assertTrue(SearchDatabase.mergeHistoryEntries(merged, imported, 0).isEmpty());
    }
}
