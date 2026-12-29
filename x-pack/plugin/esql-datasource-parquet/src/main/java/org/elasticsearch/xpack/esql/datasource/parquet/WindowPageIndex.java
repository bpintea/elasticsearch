/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.esql.datasource.parquet;

import org.apache.parquet.format.PageHeader;
import org.apache.parquet.format.PageType;
import org.apache.parquet.format.Util;
import org.apache.parquet.hadoop.metadata.ColumnChunkMetaData;
import org.apache.parquet.internal.column.columnindex.OffsetIndex;
import org.apache.parquet.internal.column.columnindex.OffsetIndexBuilder;
import org.elasticsearch.core.Nullable;
import org.elasticsearch.xpack.esql.datasources.spi.StorageObject;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * Builds the offset index a file was written without, by reading the page headers of one column chunk. The
 * windows of a row group share it, so each fetches and decodes its own pages instead of the whole chunk.
 */
final class WindowPageIndex {

    /** First read at a page start. A header is tens of bytes unless it carries long min/max values. */
    private static final int PROBE_BYTES = 1024;

    private WindowPageIndex() {}

    /**
     * The data pages of {@code column}, or {@code null} when its headers do not add up to {@code groupRows}
     * rows. Only for a non-repeated column: a v1 header counts values, which are rows only there.
     */
    @Nullable
    static OffsetIndex read(StorageObject object, ColumnChunkMetaData column, long groupRows) throws IOException {
        long fileLength = object.length();
        long position = column.getStartingPos();
        long values = column.getValueCount();
        long rows = 0;
        long seen = 0;
        OffsetIndexBuilder builder = OffsetIndexBuilder.getBuilder();
        // Stops on the value count, as the sequential page walk does: the chunk's byte size can undercount.
        while (seen < values) {
            int[] headerBytes = new int[1];
            PageHeader header = readHeader(object, position, fileLength, headerBytes);
            if (header == null || header.getCompressed_page_size() < 0) {
                return null;
            }
            long pageBytes = (long) headerBytes[0] + header.getCompressed_page_size();
            if (pageBytes > Integer.MAX_VALUE || position + pageBytes > fileLength) {
                return null;
            }
            long pageValues;
            long pageRows;
            if (header.type == PageType.DATA_PAGE && header.data_page_header != null) {
                pageValues = pageRows = header.data_page_header.num_values;
            } else if (header.type == PageType.DATA_PAGE_V2 && header.data_page_header_v2 != null) {
                pageValues = header.data_page_header_v2.num_values;
                pageRows = header.data_page_header_v2.num_rows;
            } else {
                position += pageBytes;
                continue;
            }
            if (pageValues <= 0 || pageRows <= 0) {
                return null;
            }
            builder.add(position, (int) pageBytes, rows);
            position += pageBytes;
            seen += pageValues;
            rows += pageRows;
        }
        return rows == groupRows ? builder.build() : null;
    }

    /** The header at {@code position} and its encoded length, or {@code null} when none parses before the file ends. */
    @Nullable
    private static PageHeader readHeader(StorageObject object, long position, long fileLength, int[] headerBytes) throws IOException {
        for (long probe = PROBE_BYTES;; probe *= 8) {
            int length = (int) Math.min(Math.min(probe, fileLength - position), Integer.MAX_VALUE - 8);
            if (length <= 0) {
                return null;
            }
            byte[] bytes = new byte[length];
            ByteBuffer target = ByteBuffer.wrap(bytes);
            while (target.hasRemaining()) {
                if (object.readBytes(position + target.position(), target) <= 0) {
                    return null;
                }
            }
            ByteArrayInputStream in = new ByteArrayInputStream(bytes);
            try {
                PageHeader header = Util.readPageHeader(in);
                headerBytes[0] = length - in.available();
                return header;
            } catch (IOException | RuntimeException e) {
                // A header cut short by the probe fails to parse. Only a probe that reached the end of the
                // file proves the header itself is broken.
                if (length < probe) {
                    return null;
                }
            }
        }
    }
}
