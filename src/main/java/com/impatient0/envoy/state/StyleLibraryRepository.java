package com.impatient0.envoy.state;

import java.util.List;
import java.util.Optional;
import org.jdbi.v3.sqlobject.config.RegisterConstructorMapper;
import org.jdbi.v3.sqlobject.customizer.Bind;
import org.jdbi.v3.sqlobject.customizer.BindMethods;
import org.jdbi.v3.sqlobject.statement.SqlQuery;
import org.jdbi.v3.sqlobject.statement.SqlUpdate;

/**
 * Jdbi 3 repository for reusable {@code style_library_profiles} rows (ADR 0017 §1).
 */
@RegisterConstructorMapper(StyleLibraryProfile.class)
public interface StyleLibraryRepository {

    @SqlQuery("""
            SELECT slug, name, description, curated_json, metrics_json, pragmatics_json,
                   source_meta_json, curated_model, created_at, updated_at
            FROM style_library_profiles
            ORDER BY slug ASC
            """)
    List<StyleLibraryProfile> findAll();

    @SqlQuery("""
            SELECT slug, name, description, curated_json, metrics_json, pragmatics_json,
                   source_meta_json, curated_model, created_at, updated_at
            FROM style_library_profiles
            WHERE slug = :slug
            """)
    Optional<StyleLibraryProfile> findBySlug(@Bind("slug") String slug);

    @SqlQuery("SELECT slug FROM style_library_profiles ORDER BY slug ASC")
    List<String> findAllSlugs();

    @SqlQuery("SELECT EXISTS(SELECT 1 FROM style_library_profiles WHERE slug = :slug)")
    boolean existsBySlug(@Bind("slug") String slug);

    @SqlUpdate("""
            INSERT INTO style_library_profiles (
                slug, name, description, curated_json, metrics_json, pragmatics_json,
                source_meta_json, curated_model, created_at, updated_at
            ) VALUES (
                :slug, :name, :description, :curatedJson, :metricsJson, :pragmaticsJson,
                :sourceMetaJson, :curatedModel, :createdAt, :updatedAt
            )
            """)
    void insert(@BindMethods StyleLibraryProfile profile);

    @SqlUpdate("""
            UPDATE style_library_profiles
            SET name = :name,
                description = :description,
                curated_json = :curatedJson,
                metrics_json = :metricsJson,
                pragmatics_json = :pragmaticsJson,
                source_meta_json = :sourceMetaJson,
                curated_model = :curatedModel,
                updated_at = :updatedAt
            WHERE slug = :slug
            """)
    int update(@BindMethods StyleLibraryProfile profile);

    @SqlUpdate("DELETE FROM style_library_profiles WHERE slug = :slug")
    int deleteBySlug(@Bind("slug") String slug);
}
