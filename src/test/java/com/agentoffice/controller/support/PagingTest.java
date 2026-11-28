package com.agentoffice.controller.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

class PagingTest {
    private final List<Integer> all = IntStream.range(0, 120).boxed().toList();

    @Test void macDinhLay50DongDauVaGhiTong() {
        MockHttpServletResponse res = new MockHttpServletResponse();
        assertThat(Paging.slice(all, null, null, res)).hasSize(50).startsWith(0);
        assertThat(res.getHeader("X-Total-Count")).isEqualTo("120");
    }

    @Test void trangCuoiVaVuotQuaCuoi() {
        MockHttpServletResponse res = new MockHttpServletResponse();
        assertThat(Paging.slice(all, 2, 50, res)).hasSize(20).startsWith(100);
        assertThat(Paging.slice(all, 9, 50, res)).isEmpty();
    }

    @Test void sizeBiChanTrenVaDuoi() {
        MockHttpServletResponse res = new MockHttpServletResponse();
        assertThat(Paging.slice(all, 0, 9999, res)).hasSize(120);
        assertThat(Paging.slice(all, 0, 0, res)).hasSize(1);
        assertThat(Paging.slice(all, -5, 10, res)).hasSize(10).startsWith(0);
    }
}
