package com.eurobuddha.maxima.core.board;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Function;

/** Visit board posts with their replies, including replies to replies. */
public final class BoardThreads {
    private BoardThreads() { }

    public static <T> void visit(List<T> posts, Function<T, String> id, Function<T, String> parent,
                                 BiConsumer<T, T> visitor) {
        Map<String, T> byId = new HashMap<>();
        Map<String, List<T>> replies = new HashMap<>();
        for (T post : posts) {
            byId.put(id.apply(post), post);
            String ref = parent.apply(post);
            if (!ref.isEmpty()) replies.computeIfAbsent(ref, key -> new ArrayList<>()).add(post);
        }
        Set<String> visited = new HashSet<>();
        ArrayDeque<T> pending = new ArrayDeque<>();
        for (T post : posts) {
            if (!byId.containsKey(parent.apply(post))) pending.addLast(post);
        }
        // Missing parents become roots. A malformed cycle has no root, so visit any
        // leftover entries too. The visited set prevents duplicate rows and cycles.
        pending.addAll(posts);
        while (!pending.isEmpty()) {
            T post = pending.removeFirst();
            String key = id.apply(post);
            if (visited.contains(key)) continue;
            String ref = parent.apply(post);
            visitor.accept(post, visited.contains(ref) ? byId.get(ref) : null);
            visited.add(key);
            List<T> children = replies.getOrDefault(key, Collections.emptyList());
            for (int i = children.size() - 1; i >= 0; i--) pending.addFirst(children.get(i));
        }
    }
}
