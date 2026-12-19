package thesis.webplatform.catalog.sync;

import java.util.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import thesis.webplatform.catalog.CatalogSourceReader;
import static org.assertj.core.api.Assertions.*;

class CatalogM2ProjectionTest {
    private final JsonMapper json=new JsonMapper();
    @Test void manualProjectionKeepsRawInputsAndDoesNotInventNormalizedEvidence(){
        var raw=json.createObjectNode();CatalogSourceReader.HEADERS.forEach(raw::putNull);
        raw.put("title","Cốc <script>");raw.put("category_path","Đồ bếp");raw.put("color_raw","màu chưa rõ");
        raw.put("size_raw","Queen");raw.put("color","Black");raw.put("size_dim1_cm","99");raw.put("source_file","amazon.csv");raw.put("source_row","12");
        String before=raw.toString();var projected=CatalogManualProjection.project(raw,"ADMIN",true);
        assertThat(raw.toString()).isEqualTo(before);
        assertThat(projected.path("embedding_text").asString()).isEqualTo("title: Cốc <script> | category_path: Đồ bếp | color_raw: màu chưa rõ | size_raw: Queen");
        for(String key:List.of("color","size_dim1_cm","source_file","source_row","image_url_verified"))assertThat(projected.path(key).isNull()).isTrue();
        assertThat(projected.path("size_raw").asString()).isEqualTo("Queen");
        assertThat(CatalogManualProjection.project(raw,"DATASET1",false)).isSameAs(raw);
        assertThat(CatalogManualProjection.project(raw,"DATASET1",true).path("source_file").asString()).isEqualTo("amazon.csv");
    }
    @Test void mediaAllowsOnlyHttpsOrExactPublicAssetPath(){
        String asset="/media/94dc6b50-4e1d-4677-a59a-0a47d9bfb272";
        assertThat(CatalogMediaUrl.valid(null)).isFalse();
        assertThat(CatalogMediaUrl.valid(asset)).isTrue();assertThat(CatalogMediaUrl.valid("https://example.com/image.png")).isTrue();
        for(String url:List.of("//evil.test/image",asset+"?preview=1",asset+"#x",asset+"/../x","/api/admin/media/94dc6b50-4e1d-4677-a59a-0a47d9bfb272","http://127.0.0.1:8080"+asset,"file:///tmp/a","/media/94dc6b50-4e1d-1677-a59a-0a47d9bfb272"))assertThat(CatalogMediaUrl.valid(url)).as(url).isFalse();
    }
}
