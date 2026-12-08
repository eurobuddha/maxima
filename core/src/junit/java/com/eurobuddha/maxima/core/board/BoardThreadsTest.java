package com.eurobuddha.maxima.core.board;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;

public final class BoardThreadsTest {
    @Test public void postsStayInPostingOrderAndRepliesCarryTheirParent() {
        List<String> visible = new ArrayList<>();
        BoardThreads.visit(List.of(new String[]{"root", ""}, new String[]{"first", "root"},
                        new String[]{"other", ""}, new String[]{"nested", "first"},
                        new String[]{"orphan", "missing"}, new String[]{"self", "self"},
                        new String[]{"late", "root"}),
                post -> post[0], post -> post[1],
                (post, parent) -> visible.add(post[0] + (parent == null ? "" : "/" + parent[0])));
        assertEquals(List.of("root", "first/root", "other", "nested/first", "orphan", "self", "late/root"), visible);
    }
}
