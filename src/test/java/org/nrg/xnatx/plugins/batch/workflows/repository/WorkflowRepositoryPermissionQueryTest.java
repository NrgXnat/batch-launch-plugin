/*
 * xnatx-batch-launch-plugin: org.nrg.xnatx.plugins.batch.workflows.repository.WorkflowRepositoryPermissionQueryTest
 * XNAT http://www.xnat.org
 * Copyright (c) 2026, Washington University School of Medicine
 * All Rights Reserved
 *
 * Released under the Simplified BSD.
 */

package org.nrg.xnatx.plugins.batch.workflows.repository;

import org.apache.commons.io.IOUtils;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.PostgreSQLContainer;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.Assume.assumeTrue;

/**
 * The workflow listing query for users who aren't data admins, on a real PostgreSQL database.
 *
 * The listing used to join the workflows to every permission the user has, from
 * {@code data_type_fns_get_user_access_by_project}, which reads and joins every field mapping in the database.
 * {@link WorkflowRepository#permittedWorkflowsQuery(String, String)} reads only the mappings whose field and value can
 * match one of the listed workflows. These tests run both queries on a fixture shaped like XNAT's workflow and security
 * tables, with the function loaded from XNAT's own init script, and compare every row: for workflows on experiments,
 * assessors, subjects, projects and archive specifications, shared data, guest access, '*' mappings, collaborators who
 * can read but not edit a project, launch time limits and pages. They also count the mapping rows each query reads.
 *
 * The tests run on PostgreSQL 12 and 16 with Testcontainers, and are skipped when Docker isn't available.
 */
@RunWith(Parameterized.class)
public class WorkflowRepositoryPermissionQueryTest {
    private static final String ACCESS_FUNCTIONS = "META-INF/xnat/scripts/init_data_type_access_functions.sql";

    private static final Map<String, PostgreSQLContainer<?>> CONTAINERS = new HashMap<>();

    private static final int PROJECTS = 600;

    private static final List<String> USERS = Arrays.asList("guest", "member", "owner", "collaborator", "manygroups", "starred", "sharer", "stranger", "archivist");

    private static final String PAGE = " ORDER BY wrk_workflowdata_id DESC LIMIT :rowLimit OFFSET :rowOffset";

    /** The listings WorkflowRepository builds for users who aren't data admins: base query, ID, archive ID. */
    private static final List<String[]> LISTINGS = Arrays.asList(new String[]{"experiment", WorkflowRepository.QUERY_EXPT_WFS, "E1", null},
                                                                 new String[]{"shared experiment", WorkflowRepository.QUERY_EXPT_WFS, "E2", null},
                                                                 new String[]{"public experiment", WorkflowRepository.QUERY_EXPT_WFS, "E3", null},
                                                                 new String[]{"experiment with many workflows", WorkflowRepository.QUERY_EXPT_WFS, "E4", null},
                                                                 new String[]{"subject", WorkflowRepository.QUERY_SUBJECT_WFS, "S1", null},
                                                                 new String[]{"shared subject", WorkflowRepository.QUERY_SUBJECT_WFS, "S2", null},
                                                                 new String[]{"project", WorkflowRepository.QUERY_PROJECT_WFS, "P1", "1"},
                                                                 new String[]{"other project", WorkflowRepository.QUERY_PROJECT_WFS, "P2", "2"},
                                                                 new String[]{"public project", WorkflowRepository.QUERY_PROJECT_WFS, "P3", "3"},
                                                                 new String[]{"project with only an archive workflow", WorkflowRepository.QUERY_PROJECT_WFS, "P4", "4"},
                                                                 new String[]{"user", WorkflowRepository.QUERY_WFS, null, null});

    @Parameterized.Parameters(name = "{0}")
    public static List<String> databases() {
        return Arrays.asList("postgres:12", "postgres:16");
    }

    @Parameterized.Parameter
    public String image;

    @AfterClass
    public static void stopContainers() {
        CONTAINERS.values().forEach(PostgreSQLContainer::stop);
        CONTAINERS.clear();
    }

    @Before
    public void createFixture() throws SQLException, IOException {
        assumeTrue("Docker is not available, skipping the workflow permission query tests", DockerClientFactory.instance().isDockerAvailable());
        _container = CONTAINERS.computeIfAbsent(image, name -> {
            final PostgreSQLContainer<?> container = new PostgreSQLContainer<>(name);
            container.start();
            return container;
        });
        _schema = "fixture_" + UUID.randomUUID().toString().replace("-", "");
        try (final Connection connection = connect(); final Statement statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA " + _schema);
            _created = true;
            statement.execute("SET search_path = " + _schema);
            statement.execute(FIXTURE_TABLES);
            statement.execute(fixtureData());
            statement.execute(accessByProjectFunction().replace("public.", _schema + "."));
            statement.execute("ANALYZE " + String.join(", ", TABLES));
        }
    }

    @After
    public void dropFixture() throws SQLException {
        if (_created) {
            try (final Connection connection = connect(); final Statement statement = connection.createStatement()) {
                statement.execute("DROP SCHEMA " + _schema + " CASCADE");
            }
        }
    }

    @Test
    public void listsTheSameWorkflowsAsThePreviousQuery() throws SQLException {
        withTemplate(template -> {
            for (final String user : USERS) {
                for (final String[] listing : LISTINGS) {
                    for (final int days : new int[]{0, 30}) {
                        final String workflows = listing[1] + daysSuffix(days, listing[1].equals(WorkflowRepository.QUERY_PROJECT_WFS));
                        final String context   = user + ", " + listing[0] + ", " + days + " days";

                        final List<String> before = rows(template, previousQuery(workflows, ""), user, listing, 0, 0);
                        assertThat(rows(template, WorkflowRepository.permittedWorkflowsQuery(workflows, ""), user, listing, 0, 0))
                                .as(context).containsExactlyInAnyOrderElementsOf(before);

                        for (final int offset : new int[]{0, 50}) {
                            assertThat(rows(template, WorkflowRepository.permittedWorkflowsQuery(workflows, PAGE), user, listing, 50, offset))
                                    .as(context + ", page from " + offset)
                                    .containsExactlyElementsOf(rows(template, previousQuery(workflows, PAGE), user, listing, 50, offset));
                        }
                    }
                }
            }
            return null;
        });
    }

    @Test
    public void eachUserSeesWhatTheirPermissionsAllow() throws SQLException {
        withTemplate(template -> {
            // E1 in P1 has workflows on the session and its current and former assessors.
            assertThat(ids(template, "member", LISTINGS.get(0))).containsOnly("E1", "A1", "AH1").hasSize(5);
            assertThat(ids(template, "collaborator", LISTINGS.get(0))).hasSize(5);
            assertThat(ids(template, "stranger", LISTINGS.get(0))).isEmpty();
            assertThat(ids(template, "guest", LISTINGS.get(0))).isEmpty();
            assertThat(ids(template, "starred", LISTINGS.get(0))).isEmpty();
            // E2 belongs to P2 and is shared into P1: P1's member sees it through the share, P2's through the project.
            assertThat(ids(template, "member", LISTINGS.get(1))).containsExactly("E2");
            assertThat(ids(template, "sharer", LISTINGS.get(1))).containsExactly("E2");
            assertThat(ids(template, "owner", LISTINGS.get(1))).containsExactly("E2");
            // E3 is in the public project P3.
            assertThat(ids(template, "stranger", LISTINGS.get(2))).containsExactly("E3");
            // A project's own and archive workflows need edit access to the project; its data needs read access.
            assertThat(ids(template, "owner", LISTINGS.get(6))).contains("P1", "1", "E1", "S1");
            assertThat(ids(template, "collaborator", LISTINGS.get(6))).doesNotContain("P1", "1").contains("E1", "S1");
            assertThat(ids(template, "member", LISTINGS.get(6))).doesNotContain("P1", "1").contains("E1", "S1");
            // A mapping on the archive specification's own project field is matched by the workflow's ID.
            assertThat(ids(template, "archivist", LISTINGS.get(6))).containsExactly("1");
            assertThat(ids(template, "owner", LISTINGS.get(9))).contains("4");
            assertThat(ids(template, "member", LISTINGS.get(9))).isEmpty();
            // P2's listing, for a collaborator on P1 only: E2 and S2 are shared into P1.
            assertThat(ids(template, "manygroups", LISTINGS.get(7))).containsOnly("E2", "S2");
            return null;
        });
    }

    @Test
    public void theListingReadsOnlyTheMappingsItCanMatch() throws SQLException {
        // With the index on the mappings' field and value that XNAT 1.11 creates, the listing finds its mappings
        // through it. Without the index it reads the table once, but joins only the matching mappings.
        withTemplate(template -> {
            template.getJdbcTemplate().execute("CREATE INDEX ON xdat_field_mapping (field, field_value); ANALYZE xdat_field_mapping");
            return null;
        });
        final long mappings = withTemplate(template -> template.getJdbcTemplate().queryForObject("SELECT count(*) FROM xdat_field_mapping", Long.class));

        for (final String user : Arrays.asList("member", "manygroups", "guest")) {
            for (final String[] listing : LISTINGS.subList(0, 6)) {
                final String workflows = listing[1];
                assertThat(mappingRowsRead(previousQuery(workflows, PAGE), user, listing)).as("previous query, %s, %s", user, listing[0]).isGreaterThanOrEqualTo(mappings);
                assertThat(mappingRowsRead(WorkflowRepository.permittedWorkflowsQuery(workflows, PAGE), user, listing)).as("%s, %s", user, listing[0]).isLessThan(mappings / 10);
            }
        }
    }

    /** The query WorkflowRepository built for users who aren't data admins before it read only the matching mappings. */
    private static String previousQuery(final String workflowQuery, final String limitSuffix) {
        final String projectTypes = "'arc:project','xnat:projectData'";
        return "WITH wrkSubQ AS " +
               "   (" + workflowQuery + "), " +
               "permSub1 AS (SELECT * FROM data_type_fns_get_user_access_by_project(:username)), " +
               "permSub2 AS (SELECT 'arc:project'::varchar AS data_type, " +
               "   ap.arc_project_id::varchar              AS project, " +
               "   FALSE                                   AS shared, " +
               "   permSub1.can_create, " +
               "   permSub1.can_read, " +
               "   permSub1.can_edit, " +
               "   permSub1.can_delete, " +
               "   permSub1.can_active " +
               "       FROM permSub1 " +
               "           INNER JOIN arc_project ap ON permSub1.data_type = 'xnat:projectData' AND permSub1.project = ap.id), " +
               "permSubQ AS (SELECT DISTINCT data_type, project, shared FROM " +
               "   (SELECT * FROM permSub1 UNION SELECT * FROM permSub2) AS dta " +
               "       WHERE dta.data_type IN (" + projectTypes + ") AND dta.can_edit " +
               "       OR dta.data_type NOT IN (" + projectTypes + ") AND dta.can_read)" +
               "SELECT wrk_workflowdata_id, label, id, COALESCE(shared_project, externalid) AS externalid, " +
               "       pipeline_name, wrkSubQ.data_type, comments, details, justification, launch_time, status, " +
               "       step_description, percentagecomplete, last_modified, create_user, jobid FROM permSubQ " +
               "       LEFT JOIN wrkSubQ ON " +
               "              (permSubQ.data_type IN (" + projectTypes + ") AND " +
               "                   permSubQ.data_type = wrkSubQ.data_type AND NOT permSubQ.shared AND " +
               "                   permSubQ.project = wrkSubQ.id) " +
               "              OR " +
               "              (permSubQ.data_type NOT IN (" + projectTypes + ") AND " +
               "                   permSubQ.data_type = wrkSubQ.data_type AND NOT permSubQ.shared AND " +
               "                   permSubQ.project = wrkSubQ.externalId) " +
               "               OR " +
               "              (permSubQ.data_type NOT IN (" + projectTypes + ") AND " +
               "                   permSubQ.data_type = wrkSubQ.data_type AND permSubQ.shared AND " +
               "                   permSubQ.project = wrkSubQ.shared_project AND " +
               "                   wrkSubQ.shared_project != wrkSubQ.externalId) " +
               "      WHERE wrk_workflowdata_id IS NOT NULL " + limitSuffix;
    }

    /** As WorkflowRepository.getDaysSuffix. */
    private static String daysSuffix(final int days, final boolean useAnd) {
        return days > 0 ? (useAnd ? " AND " : " WHERE ") + " launch_time > (now() - INTERVAL '" + days + " days') " : "";
    }

    private static MapSqlParameterSource parameters(final String user, final String[] listing, final int limit, final int offset) {
        final MapSqlParameterSource parameters = new MapSqlParameterSource("username", user).addValue("rowLimit", limit).addValue("rowOffset", offset);
        if (listing[2] != null) {
            parameters.addValue("id", listing[2]);
        }
        if (listing[3] != null) {
            parameters.addValue("arcId", listing[3]);
        }
        return parameters;
    }

    /** Every column of every row, as text. */
    private static List<String> rows(final NamedParameterJdbcTemplate template, final String query, final String user, final String[] listing, final int limit, final int offset) {
        return template.query(query, parameters(user, listing, limit, offset), (result, index) -> {
            final List<String> values = new ArrayList<>();
            for (int column = 1; column <= result.getMetaData().getColumnCount(); column++) {
                values.add(result.getMetaData().getColumnName(column) + "=" + result.getString(column));
            }
            return String.join(" ", values);
        });
    }

    private static List<String> ids(final NamedParameterJdbcTemplate template, final String user, final String[] listing) {
        return template.query(WorkflowRepository.permittedWorkflowsQuery(listing[1], ""), parameters(user, listing, 0, 0), (result, index) -> result.getString("id"));
    }

    /**
     * Mapping rows the query reads, from the table's counters for the current transaction: rows from sequential scans
     * and rows fetched through indexes, bitmap scans included. Function calls count too.
     */
    private long mappingRowsRead(final String query, final String user, final String[] listing) throws SQLException {
        try (final Connection connection = connect()) {
            connection.setAutoCommit(false);
            try (final Statement statement = connection.createStatement()) {
                statement.execute("SET search_path = " + _schema);
            }
            final NamedParameterJdbcTemplate template = new NamedParameterJdbcTemplate(new SingleConnectionDataSource(connection, true));
            template.queryForList(query, parameters(user, listing, 50, 0));
            final Long read = template.getJdbcTemplate().queryForObject("SELECT seq_tup_read + coalesce(idx_tup_fetch, 0) FROM pg_stat_xact_user_tables WHERE relid = 'xdat_field_mapping'::regclass", Long.class);
            connection.rollback();
            return read == null ? 0 : read;
        }
    }

    private <T> T withTemplate(final Function<NamedParameterJdbcTemplate, T> function) throws SQLException {
        try (final Connection connection = connect()) {
            try (final Statement statement = connection.createStatement()) {
                statement.execute("SET search_path = " + _schema);
            }
            return function.apply(new NamedParameterJdbcTemplate(new SingleConnectionDataSource(connection, true)));
        }
    }

    private Connection connect() throws SQLException {
        return DriverManager.getConnection(_container.getJdbcUrl(), _container.getUsername(), _container.getPassword());
    }

    /** data_type_fns_get_user_access_by_project from XNAT's init script, which the web jar on the classpath carries. */
    private static String accessByProjectFunction() throws IOException {
        final String script;
        try (final InputStream input = WorkflowRepositoryPermissionQueryTest.class.getClassLoader().getResourceAsStream(ACCESS_FUNCTIONS)) {
            assertThat(input).as(ACCESS_FUNCTIONS).isNotNull();
            script = IOUtils.toString(input, StandardCharsets.UTF_8);
        }
        final int start = script.indexOf("CREATE OR REPLACE FUNCTION public.data_type_fns_get_user_access_by_project(");
        assertThat(start).as("data_type_fns_get_user_access_by_project in %s", ACCESS_FUNCTIONS).isNotNegative();
        final int bodyStart = script.indexOf("$_$", start);
        final int bodyEnd   = script.indexOf("$_$", bodyStart + 3);
        return script.substring(start, script.indexOf(';', bodyEnd) + 1);
    }

    private static final List<String> TABLES = Arrays.asList("wrk_workflowdata", "wrk_workflowdata_meta_data", "xdat_user", "xnat_experimentdata",
                                                             "xnat_experimentdata_share", "xnat_subjectdata", "xnat_projectparticipant",
                                                             "xnat_imageassessordata", "xnat_imageassessordata_history", "xnat_subjectassessordata",
                                                             "xnat_subjectassessordata_history", "arc_project", "xdat_usergroup", "xdat_user_groupid",
                                                             "xdat_element_access", "xdat_field_mapping_set", "xdat_field_mapping");

    /** The columns the queries use, with the primary keys and the indexes XFT gives XNAT's keys and IDs. */
    private static final String FIXTURE_TABLES = String.join("\n",
            "CREATE TABLE wrk_workflowdata (wrk_workflowdata_id SERIAL PRIMARY KEY, id VARCHAR(255), externalid VARCHAR(255), pipeline_name VARCHAR(255),",
            "                               data_type VARCHAR(255), comments TEXT, details TEXT, justification TEXT, launch_time TIMESTAMP, status VARCHAR(255),",
            "                               step_description VARCHAR(255), percentagecomplete VARCHAR(255), workflowdata_info INTEGER, create_user VARCHAR(255),",
            "                               jobid VARCHAR(255), category VARCHAR(255));",
            "CREATE TABLE wrk_workflowdata_meta_data (meta_data_id SERIAL PRIMARY KEY, insert_user_xdat_user_id INTEGER, insert_date TIMESTAMP, last_modified TIMESTAMP);",
            "CREATE TABLE xdat_user (xdat_user_id INTEGER PRIMARY KEY, login VARCHAR(255));",
            "CREATE TABLE xnat_experimentdata (id VARCHAR(255) PRIMARY KEY, label VARCHAR(255), project VARCHAR(255), extension INTEGER);",
            "CREATE TABLE xnat_experimentdata_share (xnat_experimentdata_share_id SERIAL PRIMARY KEY, sharing_share_xnat_experimentda_id VARCHAR(255), label VARCHAR(255), project VARCHAR(255));",
            "CREATE TABLE xnat_subjectdata (id VARCHAR(255) PRIMARY KEY, label VARCHAR(255), project VARCHAR(255));",
            "CREATE TABLE xnat_projectparticipant (xnat_projectparticipant_id SERIAL PRIMARY KEY, subject_id VARCHAR(255), label VARCHAR(255), project VARCHAR(255));",
            "CREATE TABLE xnat_imageassessordata (id VARCHAR(255) PRIMARY KEY, imagesession_id VARCHAR(255));",
            "CREATE TABLE xnat_imageassessordata_history (history_id SERIAL PRIMARY KEY, id VARCHAR(255), imagesession_id VARCHAR(255));",
            "CREATE TABLE xnat_subjectassessordata (id VARCHAR(255) PRIMARY KEY, subject_id VARCHAR(255));",
            "CREATE TABLE xnat_subjectassessordata_history (history_id SERIAL PRIMARY KEY, id VARCHAR(255), subject_id VARCHAR(255));",
            "CREATE TABLE arc_project (arc_project_id INTEGER PRIMARY KEY, id VARCHAR(255));",
            "CREATE TABLE xdat_usergroup (xdat_usergroup_id SERIAL PRIMARY KEY, id VARCHAR(255));",
            "CREATE TABLE xdat_user_groupid (xdat_user_groupid_id SERIAL PRIMARY KEY, groupid VARCHAR(255), groups_groupid_xdat_user_xdat_user_id INTEGER);",
            "CREATE TABLE xdat_element_access (xdat_element_access_id SERIAL PRIMARY KEY, element_name VARCHAR(255), xdat_usergroup_xdat_usergroup_id INTEGER, xdat_user_xdat_user_id INTEGER);",
            "CREATE TABLE xdat_field_mapping_set (xdat_field_mapping_set_id SERIAL PRIMARY KEY, permissions_allow_set_xdat_elem_xdat_element_access_id INTEGER);",
            "CREATE TABLE xdat_field_mapping (xdat_field_mapping_id SERIAL PRIMARY KEY, xdat_field_mapping_set_xdat_field_mapping_set_id INTEGER, field VARCHAR(255),",
            "                                 field_value VARCHAR(255), read_element INTEGER, edit_element INTEGER, create_element INTEGER, delete_element INTEGER, active_element INTEGER);",
            "CREATE INDEX ON wrk_workflowdata (id);",
            "CREATE INDEX ON wrk_workflowdata (externalid);",
            "CREATE INDEX ON xnat_experimentdata (project);",
            "CREATE INDEX ON xnat_experimentdata_share (sharing_share_xnat_experimentda_id);",
            "CREATE INDEX ON xnat_projectparticipant (subject_id);",
            "CREATE INDEX ON xnat_imageassessordata (imagesession_id);",
            "CREATE INDEX ON xnat_imageassessordata_history (imagesession_id);",
            "CREATE INDEX ON xnat_subjectassessordata (subject_id);",
            "CREATE INDEX ON xnat_subjectassessordata_history (subject_id);",
            "CREATE INDEX ON xdat_user (login);",
            "CREATE INDEX ON xdat_usergroup (id);",
            "CREATE INDEX ON xdat_user_groupid (groupid);",
            "CREATE INDEX ON xdat_user_groupid (groups_groupid_xdat_user_xdat_user_id);",
            "CREATE INDEX ON xdat_element_access (xdat_usergroup_xdat_usergroup_id);",
            "CREATE INDEX ON xdat_element_access (xdat_user_xdat_user_id);",
            "CREATE INDEX ON xdat_field_mapping_set (permissions_allow_set_xdat_elem_xdat_element_access_id);",
            "CREATE INDEX ON xdat_field_mapping (xdat_field_mapping_set_xdat_field_mapping_set_id);");

    /**
     * Projects P1 to P600 with owner, member and collaborator groups, as XNAT creates them: an element access per data
     * type with a mapping for its project field and its share field (the project type has only its ID field). Owners
     * can edit everything, members everything but the project itself, collaborators only read. Guest reads the public project P3. "starred" is in a group whose
     * mappings have the value '*', which the listing has never matched. "manygroups" is a collaborator on P1 and a member
     * of 50 other projects; "sharer" is a member of P2; "archivist" has only a mapping on the archive specification 1.
     *
     * Data: session E1 in P1 with an assessor A1 and a former assessor AH1, subject S1, experiment E2 in P2 shared into
     * P1, subject S2 in P2 shared into P1, experiment E3 in P3, E4 in P1 with 70 workflows, and 2,000 workflows on
     * other experiments across the projects. Workflows on P1 itself, on its archive specification (1), on P4's archive
     * specification alone (4, P4's owner is "owner"), and one launched 90 days ago.
     */
    private static String fixtureData() {
        final List<String> types = Arrays.asList("xnat:mrSessionData", "xnat:qcAssessmentData", "xnat:subjectData", "xnat:petSessionData");
        final String typeValues = types.stream().map(type -> "('" + type + "/project'), ('" + type + "/sharing/share/project')").collect(Collectors.joining(", "));
        return String.join("\n",
                "INSERT INTO xdat_user VALUES (1, 'guest'), (2, 'member'), (3, 'owner'), (4, 'collaborator'), (5, 'manygroups'), (6, 'starred'), (7, 'sharer'), (8, 'stranger'), (9, 'archivist');",
                "INSERT INTO arc_project SELECT p, 'P' || p FROM generate_series(1, " + PROJECTS + ") p;",
                "INSERT INTO xdat_usergroup (id) SELECT 'P' || p || '_' || r FROM generate_series(1, " + PROJECTS + ") p CROSS JOIN (VALUES ('owner'), ('member'), ('collaborator')) roles(r);",
                "INSERT INTO xdat_usergroup (id) VALUES ('STARRED'), ('ARCHIVE');",
                "CREATE TEMPORARY TABLE fixture_fields (field) AS VALUES " + typeValues + ", ('xnat:projectData/ID');",
                "INSERT INTO xdat_element_access (element_name, xdat_usergroup_xdat_usergroup_id) SELECT f.field, g.xdat_usergroup_id FROM xdat_usergroup g CROSS JOIN fixture_fields f WHERE g.id != 'ARCHIVE';",
                "INSERT INTO xdat_element_access (element_name, xdat_usergroup_xdat_usergroup_id) SELECT 'arc:project/project', xdat_usergroup_id FROM xdat_usergroup WHERE id = 'ARCHIVE';",
                "INSERT INTO xdat_element_access (element_name, xdat_user_xdat_user_id) SELECT f.field, 1 FROM fixture_fields f WHERE f.field LIKE '%/project' AND f.field NOT LIKE '%/sharing/%' OR f.field LIKE '%/ID';",
                "INSERT INTO xdat_field_mapping_set (permissions_allow_set_xdat_elem_xdat_element_access_id) SELECT xdat_element_access_id FROM xdat_element_access;",
                "INSERT INTO xdat_field_mapping (xdat_field_mapping_set_xdat_field_mapping_set_id, field, field_value, read_element, edit_element, create_element, delete_element, active_element) " +
                "SELECT s.xdat_field_mapping_set_id, a.element_name, " +
                "       CASE WHEN g.id = 'STARRED' THEN '*' WHEN g.id = 'ARCHIVE' THEN '1' WHEN g.id IS NULL THEN 'P3' ELSE split_part(g.id, '_', 1) END, " +
                "       1, " +
                "       CASE WHEN g.id LIKE '%_owner' OR g.id LIKE '%_member' AND a.element_name != 'xnat:projectData/ID' OR g.id IN ('STARRED', 'ARCHIVE') THEN 1 ELSE 0 END, " +
                "       CASE WHEN g.id LIKE '%_owner' OR g.id LIKE '%_member' THEN 1 ELSE 0 END, " +
                "       CASE WHEN g.id LIKE '%_owner' THEN 1 ELSE 0 END, " +
                "       1 " +
                "FROM xdat_field_mapping_set s JOIN xdat_element_access a ON a.xdat_element_access_id = s.permissions_allow_set_xdat_elem_xdat_element_access_id " +
                "     LEFT JOIN xdat_usergroup g ON g.xdat_usergroup_id = a.xdat_usergroup_xdat_usergroup_id;",
                "DROP TABLE fixture_fields;",
                "INSERT INTO xdat_user_groupid (groupid, groups_groupid_xdat_user_xdat_user_id) VALUES ('P1_member', 2), ('P1_owner', 3), ('P4_owner', 3), ('P1_collaborator', 4), ('P1_collaborator', 5), ('STARRED', 6), ('P2_member', 7), ('ARCHIVE', 9);",
                "INSERT INTO xdat_user_groupid (groupid, groups_groupid_xdat_user_xdat_user_id) SELECT 'P' || p || '_member', 5 FROM generate_series(10, 59) p;",
                "INSERT INTO xnat_subjectdata VALUES ('S1', 'S1_label', 'P1'), ('S2', 'S2_label', 'P2');",
                "INSERT INTO xnat_projectparticipant (subject_id, label, project) VALUES ('S2', 'S2_in_P1', 'P1');",
                "INSERT INTO xnat_experimentdata VALUES ('E1', 'E1_label', 'P1', 1), ('A1', 'A1_label', 'P1', 2), ('AH1', 'AH1_label', 'P1', 2), ('E2', 'E2_label', 'P2', 4), " +
                "                                       ('E3', 'E3_label', 'P3', 1), ('E4', 'E4_label', 'P1', 1), ('SE1', 'SE1_label', 'P2', 1);",
                "INSERT INTO xnat_experimentdata SELECT 'EF' || i, 'EF' || i, 'P' || (i % " + PROJECTS + " + 1), 1 FROM generate_series(1, 2000) i;",
                "INSERT INTO xnat_experimentdata_share (sharing_share_xnat_experimentda_id, label, project) VALUES ('E2', 'E2_in_P1', 'P1');",
                "INSERT INTO xnat_imageassessordata VALUES ('A1', 'E1');",
                "INSERT INTO xnat_imageassessordata_history (id, imagesession_id) VALUES ('AH1', 'E1');",
                "INSERT INTO xnat_subjectassessordata VALUES ('E1', 'S1'), ('E4', 'S1'), ('SE1', 'S2');",
                "INSERT INTO wrk_workflowdata_meta_data (insert_user_xdat_user_id, insert_date, last_modified) SELECT 3, now() - i * INTERVAL '1 hour', now() - i * INTERVAL '1 hour' FROM generate_series(1, 3000) i;",
                // Workflows: id, external ID (the project), type, launch time.
                "INSERT INTO wrk_workflowdata (id, externalid, pipeline_name, data_type, launch_time, status, workflowdata_info, create_user, category) VALUES " +
                "  ('E1', 'P1', 'Transferred', 'xnat:mrSessionData', now() - INTERVAL '2 days', 'Complete', 1, NULL, 'DATA'), " +
                "  ('E1', 'P1', 'dcm2niix', 'xnat:mrSessionData', now() - INTERVAL '1 day', 'Complete', 2, 'member', 'DATA'), " +
                "  ('E1', 'P1', 'old run', 'xnat:mrSessionData', now() - INTERVAL '90 days', 'Failed', 3, NULL, 'DATA'), " +
                "  ('A1', 'P1', 'qc', 'xnat:qcAssessmentData', now() - INTERVAL '1 day', 'Complete', 4, NULL, 'DATA'), " +
                "  ('AH1', 'P1', 'qc', 'xnat:qcAssessmentData', now() - INTERVAL '3 days', 'Complete', 5, NULL, 'DATA'), " +
                "  ('E2', 'P2', 'pet', 'xnat:petSessionData', now() - INTERVAL '1 day', 'Complete', 6, NULL, 'DATA'), " +
                "  ('E3', 'P3', 'public', 'xnat:mrSessionData', now() - INTERVAL '1 day', 'Complete', 7, NULL, 'DATA'), " +
                "  ('S1', 'P1', 'subject edit', 'xnat:subjectData', now() - INTERVAL '1 day', 'Complete', 8, NULL, 'DATA'), " +
                "  ('S2', 'P2', 'subject edit', 'xnat:subjectData', now() - INTERVAL '1 day', 'Complete', 9, NULL, 'DATA'), " +
                "  ('P1', 'P1', 'project edit', 'xnat:projectData', now() - INTERVAL '1 day', 'Complete', 10, NULL, 'DATA'), " +
                "  ('1', 'P1', 'archive change', 'arc:project', now() - INTERVAL '1 day', 'Complete', 11, NULL, 'DATA'), " +
                "  ('P2', 'P2', 'project edit', 'xnat:projectData', now() - INTERVAL '1 day', 'Complete', 12, NULL, 'DATA'), " +
                "  ('SE1', 'P2', 'mr', 'xnat:mrSessionData', now() - INTERVAL '1 day', 'Complete', 13, NULL, 'DATA'), " +
                "  ('4', 'P4', 'archive change', 'arc:project', now() - INTERVAL '1 day', 'Complete', 13, NULL, 'DATA');",
                "INSERT INTO wrk_workflowdata (id, externalid, pipeline_name, data_type, launch_time, status, workflowdata_info, jobid, category) " +
                "SELECT 'E4', 'P1', 'run ' || i, 'xnat:mrSessionData', now() - i * INTERVAL '1 minute', 'Complete', 13 + i, 'job' || i, 'DATA' FROM generate_series(1, 70) i;",
                "INSERT INTO wrk_workflowdata (id, externalid, pipeline_name, data_type, launch_time, status, workflowdata_info, category) " +
                "SELECT 'EF' || i, 'P' || (i % " + PROJECTS + " + 1), 'filler', 'xnat:mrSessionData', now() - (i % 60) * INTERVAL '1 day', 'Complete', 84 + i, 'DATA' FROM generate_series(1, 2000) i;");
    }

    private PostgreSQLContainer<?> _container;
    private String                 _schema;
    private boolean                _created;
}
