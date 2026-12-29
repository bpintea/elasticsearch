/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.esql.action;

import org.elasticsearch.common.settings.Settings;
import org.elasticsearch.plugins.Plugin;
import org.elasticsearch.test.ESIntegTestCase;
import org.elasticsearch.xpack.esql.datasource.parquet.ParquetDataSourcePlugin;
import org.elasticsearch.xpack.esql.datasources.spi.StoragePath;
import org.elasticsearch.xpack.esql.plugin.QueryPragmas;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.elasticsearch.xpack.esql.EsqlTestUtils.getValuesList;
import static org.elasticsearch.xpack.esql.action.EsqlQueryRequest.syncEsqlQueryRequest;
import static org.hamcrest.Matchers.equalTo;

/**
 * A pruned scan that leaves fewer row groups than drivers cuts a group into row windows when a projected column is
 * wide enough to span several data pages. The windows of a group must return its rows once.
 */
@ESIntegTestCase.ClusterScope(scope = ESIntegTestCase.Scope.TEST, numDataNodes = 1)
public class ExternalParquetRowWindowIT extends AbstractExternalDataSourceIT {

    private static final int ROWS = 40_000;
    private static final int ONE_GROUP = 64 * 1024 * 1024;
    /** Makes {@code s} about 17 MB for the group: two windows' worth, not three. */
    private static final int WIDTH = 420;
    private static final String WIDE = " | WHERE x < 100 | STATS c = COUNT(*), w = MAX(LENGTH(s))";

    @Override
    protected Collection<Class<? extends Plugin>> formatPlugins() {
        return List.of(ParquetDataSourcePlugin.class);
    }

    public void testWideColumnIsCut() throws Exception {
        String dataset = registerDataset("row_windows", writeFile(), Map.of());
        assertThat(splitsScanned(dataset, WIDE, List.of(100L, WIDTH)), equalTo(2));
    }

    /** Every window decodes a narrow chunk in full, so a query that projects only those keeps the group whole. */
    public void testNarrowColumnsKeepTheGroupWhole() throws Exception {
        String dataset = registerDataset("row_windows_narrow", writeFile(), Map.of());
        assertThat(splitsScanned(dataset, " | WHERE x < 100 | STATS c = COUNT(*), m = MAX(x)", List.of(100L, 99L)), equalTo(1));
    }

    /** A {@code max_errors} budget is charged per split, so a budgeted read keeps the group whole. */
    public void testErrorBudgetKeepsTheGroupWhole() throws Exception {
        String dataset = registerDataset("row_windows_budget", writeFile(), Map.of("error_mode", "skip_row", "max_errors", 1));
        assertThat(splitsScanned(dataset, WIDE, List.of(100L, WIDTH)), equalTo(1));
    }

    private String writeFile() throws IOException {
        Path dir = createTempDir().resolve("row_windows");
        Files.createDirectories(dir);
        String pad = "x".repeat(WIDTH - 8);
        writeParquet(
            dir.resolve("a.parquet"),
            "message test { required int64 x; required binary s (UTF8); }",
            ROWS,
            ONE_GROUP,
            (g, row) -> {
                g.add("x", (long) row);
                g.add("s", String.format(Locale.ROOT, "%08d", row) + pad);
            }
        );
        return StoragePath.fileUri(dir) + "/*.parquet";
    }

    /** Asserts the single result row and returns the number of splits scanned. */
    private int splitsScanned(String dataset, String commands, List<Object> expected) {
        QueryPragmas pragmas = new QueryPragmas(Settings.builder().put(QueryPragmas.TASK_CONCURRENCY.getKey(), 8).build());
        EsqlQueryRequest request = syncEsqlQueryRequest("FROM " + dataset + commands).pragmas(pragmas).acceptedPragmaRisks(true);
        request.profile(true);
        try (EsqlQueryResponse response = run(request, TIMEOUT)) {
            assertThat(getValuesList(response), equalTo(List.of(expected)));
            return response.getExecutionInfo().queryProfile().splitsScanned();
        }
    }
}
