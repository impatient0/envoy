package com.impatient0.envoy.state;

import java.time.Instant;
import java.util.Optional;
import org.jdbi.v3.sqlobject.config.RegisterConstructorMapper;
import org.jdbi.v3.sqlobject.customizer.Bind;
import org.jdbi.v3.sqlobject.statement.SqlQuery;
import org.jdbi.v3.sqlobject.statement.SqlUpdate;

@RegisterConstructorMapper(SurfacedAbort.class)
public interface SurfacedAbortRepository {

    /**
     * Records a surfaced aborted draft job_id at most once (ADR 0003).
     *
     * @return 1 if newly inserted, 0 if already surfaced previously.
     */
    @SqlUpdate("""
            INSERT OR IGNORE INTO surfaced_aborts (job_id, chat_id, surfaced_at)
            VALUES (:jobId, :chatId, :surfacedAt)
            """)
    int recordIfAbsent(
            @Bind("jobId") String jobId,
            @Bind("chatId") long chatId,
            @Bind("surfacedAt") Instant surfacedAt);

    @SqlQuery("SELECT EXISTS(SELECT 1 FROM surfaced_aborts WHERE job_id = :jobId)")
    boolean existsByJobId(@Bind("jobId") String jobId);

    @SqlQuery("SELECT job_id, chat_id, surfaced_at FROM surfaced_aborts WHERE job_id = :jobId")
    Optional<SurfacedAbort> findByJobId(@Bind("jobId") String jobId);
}
