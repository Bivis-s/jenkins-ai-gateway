package io.jgw.core;

/**
 * Pagination block of a JSON list response.
 *
 * @param offset     offset of the first returned item
 * @param limit      effective page size (after clamping to {@link Limits#pageSize()})
 * @param total      total number of items, or {@code null} if unknown
 * @param nextOffset offset of the next page, or {@code null} on the last page
 */
public record Pagination(int offset, int limit, Integer total, Integer nextOffset) {

    /** Pagination for a slice of a list of known size. */
    public static Pagination of(int offset, int limit, int total) {
        int next = offset + limit;
        return new Pagination(offset, limit, total, next < total ? next : null);
    }
}
