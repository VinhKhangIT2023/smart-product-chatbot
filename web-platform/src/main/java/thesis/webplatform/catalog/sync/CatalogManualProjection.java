package thesis.webplatform.catalog.sync;

import java.util.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** A projection for new wire snapshots, never a rewrite of an immutable raw revision. */
public final class CatalogManualProjection {
    private CatalogManualProjection() {}
    public static JsonNode project(JsonNode raw, String source, boolean manual) {
        if (!manual && "DATASET1".equals(source)) return raw;
        if (!Set.of("DATASET1", "ADMIN").contains(source) || !raw.isObject())
            throw new CatalogSyncException("SYNC_ATTRIBUTES_INVALID");
        ObjectNode projected = (ObjectNode) raw.deepCopy();
        // Manual inputs have no validated color/size derivation. Do not copy old evidence.
        for (String key : List.of("color", "colors_json", "color_status", "color_rule", "color_needs_review",
                "has_valid_price", "has_image_url", "image_url_verified", "dq_flags")) projected.putNull(key);
        for (String key : List.of("size_dim1_cm", "size_dim2_cm", "size_source", "size_confidence", "size_status",
                "size_needs_review", "size_evidence", "size_rule", "size_basis", "size_label")) projected.putNull(key);
        if ("ADMIN".equals(source)) { projected.putNull("source_file"); projected.putNull("source_row"); }
        var parts = new ArrayList<String>();
        for (String key : List.of("title", "category_path", "description", "brand", "color_raw", "material",
                "product_dimensions_raw", "size_raw", "style", "features")) {
            var value = raw.get(key);
            if (value != null && value.isString() && !value.asString().isBlank()) parts.add(key + ": " + value.asString());
        }
        projected.put("embedding_text", String.join(" | ", parts));
        return projected;
    }
}
