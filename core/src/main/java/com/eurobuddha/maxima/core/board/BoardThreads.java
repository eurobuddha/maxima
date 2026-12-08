package com.eurobuddha.maxima.core.board;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Function;

/**
 * Visit board posts the way a chat app shows replies: every post stays in posting order, and a reply
 * is handed the post it answers so the screen can quote it on top. Nothing is regrouped or indented.
 */
public final class BoardThreads {
    private BoardThreads() { }

    public static <T> void visit(List<T> posts, Function<T, String> id, Function<T, String> parent,
                                 BiConsumer<T, T> visitor) {
        Map<String, T> byId = new HashMap<>();
        for (T post : posts) byId.put(id.apply(post), post);
        for (T post : posts) {
            String ref = parent.apply(post);
            // A missing parent (not loaded, or deleted) or a post naming itself has nothing to quote.
            T quoted = ref.isEmpty() || ref.equals(id.apply(post)) ? null : byId.get(ref);
            visitor.accept(post, quoted);
        }
    }
}
