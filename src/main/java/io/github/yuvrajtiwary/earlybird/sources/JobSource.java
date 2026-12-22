package io.github.yuvrajtiwary.earlybird.sources;

import io.github.yuvrajtiwary.earlybird.persistence.Source;
import java.util.List;

/** Reads one careers-board platform. One implementation per platform. */
public interface JobSource {

    Source source();

    /**
     * Fetches the board's currently open jobs.
     *
     * @param etag             what the last successful fetch returned as its etag, or null (a first check, or a
     *                         full list wanted). For most platforms it's the HTTP ETag: if the board hasn't
     *                         changed, it answers 304 and this returns {@link FetchResult.NotModified}. A platform
     *                         without ETags may keep its own small state there (Workday: the day of its last full
     *                         list).
     * @param withDescriptions ask for descriptions in the list even where that's expensive (Greenhouse
     *                         {@code content=true}); used once per board, on its first (baseline) check
     * @throws SourceException if the board couldn't be read
     */
    FetchResult fetch(String token, String etag, boolean withDescriptions);

    /**
     * Fills in descriptions the list left out: Greenhouse (one list call with content) and Workday (one call per
     * job). The others list them already. A job that has gone by the time it's described may be left out.
     */
    default List<SourceJob> describe(String token, List<SourceJob> jobs) {
        return jobs;
    }

    /**
     * Whether {@link #describe} needs only each job's id and link, one detail call per job (Workday, Oracle,
     * Eightfold), so jobs already stored can be described without listing the board first. Issue #241: the nightly
     * catch-up listed such boards in full, up to 50 pages each, only to find links it already had.
     */
    default boolean describesFromLinks() {
        return false;
    }

    sealed interface FetchResult {

        record NotModified() implements FetchResult {}

        /**
         * @param complete false when the platform listed only its newest jobs (Workday's regular checks, issue
         *                 #110): jobs missing from such a list may still be open, so nothing is closed from it
         */
        record Jobs(List<SourceJob> jobs, String etag, boolean complete) implements FetchResult {
            public Jobs {
                jobs = List.copyOf(jobs);
            }

            /** The whole list. */
            public Jobs(List<SourceJob> jobs, String etag) {
                this(jobs, etag, true);
            }
        }
    }
}
