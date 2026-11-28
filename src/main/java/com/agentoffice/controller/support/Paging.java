package com.agentoffice.controller.support;

import jakarta.servlet.http.HttpServletResponse;
import java.util.List;

/**
 * Phân trang tùy chọn cho các API trả mảng: ?page= (từ 0) &size= (mặc định 50, tối đa 200).
 * Kiểu trả về vẫn là mảng nên FE cũ không hỏng; tổng số dòng nằm ở header X-Total-Count.
 */
public final class Paging {
    public static final String TOTAL_HEADER = "X-Total-Count";
    public static final int DEFAULT_SIZE = 50;
    public static final int MAX_SIZE = 200;

    private Paging() {}

    public static <T> List<T> slice(List<T> all, Integer page, Integer size, HttpServletResponse res) {
        int s = size == null ? DEFAULT_SIZE : Math.min(Math.max(size, 1), MAX_SIZE);
        int p = page == null ? 0 : Math.max(page, 0);
        res.setHeader(TOTAL_HEADER, String.valueOf(all.size()));
        long from = (long) p * s;
        if (from >= all.size()) return List.of();
        return all.subList((int) from, (int) Math.min(from + s, all.size()));
    }
}
