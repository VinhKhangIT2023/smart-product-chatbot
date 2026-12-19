package thesis.webplatform.catalog;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.io.StringWriter;
import java.util.*;
import org.apache.commons.csv.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import static org.assertj.core.api.Assertions.*;

public class CatalogSourceReaderTest {
    @TempDir Path directory;
    private final ObjectMapper json=new ObjectMapper();
    private final CatalogSourceReader reader=new CatalogSourceReader(json);
    @Test void preservesQuotedMultilineBomUnicodeExactPriceAndNulls() throws Exception {
        var row=row("TEST_Case"); row.put("title","<script>\"Tên 🍚\"\nsecond line</script>".repeat(30));
        row.put("price","0.030000000001"); row.put("details_json","{\"feature\":\"a,b\"}"); row.put("description","line1\nline2");
        Path file=file("\ufeff"+csv(List.of(row),CatalogSourceReader.HEADERS));
        var snapshot=reader.read(file,hash(file)); var product=snapshot.products().get(0);
        assertThat(product.productId()).isEqualTo("TEST_Case"); assertThat(product.title()).isEqualTo(row.get("title"));
        assertThat(product.description()).isEqualTo("line1\nline2"); assertThat(product.priceUsd()).isEqualByComparingTo("0.030000000001");
        var attributes=json.readTree(product.attributesJson());
        assertThat(attributes.get("brand").isNull()).isTrue();
        assertThat(attributes.get("details_json").asString()).isEqualTo(row.get("details_json"));
        assertThat(attributes.properties()).hasSize(39);
        assertThat(product.categoryPath()).isEqualTo("Home > Kitchen");
    }
    @Test void rejectsDuplicateIdsMissingOrReorderedSchemaAndHashDrift() throws Exception {
        Path duplicate=file(csv(List.of(row("TEST_DUP"),row("TEST_DUP")),CatalogSourceReader.HEADERS));
        assertThatThrownBy(()->reader.read(duplicate,hash(duplicate))).isInstanceOf(CatalogImportException.class).hasMessageContaining("DUPLICATE_ID");
        var reordered=new ArrayList<>(CatalogSourceReader.HEADERS); Collections.swap(reordered,0,1);
        Path wrong=file(csv(List.of(row("TEST_ONE")),reordered));
        assertThatThrownBy(()->reader.read(wrong,hash(wrong))).hasMessageContaining("SCHEMA_MISMATCH");
        assertThatThrownBy(()->reader.read(wrong,"0".repeat(64))).hasMessageContaining("HASH_MISMATCH");
    }
    @Test void rejectsPrecisionCurrencyJsonAndUnsafeImageWithoutLeakingData() throws Exception {
        for (var change:List.of(Map.entry("price","0.0000000000001"),Map.entry("price","1000000000000"),
                Map.entry("price","NaN"),Map.entry("currency","VND"),Map.entry("details_json","[]"),
                Map.entry("details_json","{} {}"),Map.entry("colors_json","{}"),Map.entry("image_url","http://example.invalid/p.png"),
                Map.entry("image_url","https://user:secret@example.invalid/a"),Map.entry("leaf_category","wrong"))) {
            var row=row("TEST_INVALID"); row.put(change.getKey(),change.getValue());
            Path file=file(csv(List.of(row),CatalogSourceReader.HEADERS));
            assertThatThrownBy(()->reader.read(file,hash(file))).isInstanceOf(CatalogImportException.class)
                    .hasMessageNotContaining("user:secret").hasMessageNotContaining("example.invalid");
        }
        Path malformed=directory.resolve("invalid-utf8.csv"); Files.write(malformed,new byte[]{(byte)0xc3,0x28});
        assertThatThrownBy(()->reader.read(malformed,hash(malformed))).hasMessageContaining("MALFORMED_ARTIFACT");
    }
    @Test void treatsSearchWildcardsLiterallyAndRejectsBadFilterBoundaries() {
        assertThat(new CatalogReadService.Filter("  %_  ",null,BigDecimal.ZERO,null,0,100).keyword()).isEqualTo("%_");
        for (int size:new int[]{0,101}) assertThatThrownBy(()->new CatalogReadService.Filter("",null,null,null,0,size)).isInstanceOf(CatalogRequestException.class);
        assertThatThrownBy(()->new CatalogReadService.Filter("",null,new BigDecimal("1.1"),null,0,20)).isInstanceOf(CatalogRequestException.class);
        assertThatThrownBy(()->new CatalogReadService.Filter("",null,new BigDecimal("20"),BigDecimal.TEN,0,20)).isInstanceOf(CatalogRequestException.class);
    }
    public static Map<String,String> row(String id) {
        var row=new LinkedHashMap<String,String>(); for (String header:CatalogSourceReader.HEADERS) row.put(header,"");
        row.putAll(Map.of("product_id",id,"title","Test product","currency","USD","price","24.95","category_path","Home > Kitchen","leaf_category","Kitchen","source_file","synthetic.csv","source_row","1"));
        for (String flag:List.of("has_valid_price","has_image_url","image_url_verified","color_needs_review","size_needs_review")) row.put(flag,"0");
        row.put("has_valid_price","1"); row.put("details_json","{}"); row.put("colors_json","[]"); return row;
    }
    public static String csv(List<Map<String,String>> rows,List<String> headers) throws Exception {
        var output=new StringWriter(); try (var csv=new CSVPrinter(output,CSVFormat.RFC4180)) {
            csv.printRecord(headers); for (var row:rows) csv.printRecord(headers.stream().map(row::get).toList());
        } return output.toString();
    }
    private Path file(String text) throws Exception { Path file=directory.resolve(UUID.randomUUID()+".csv"); Files.writeString(file,text,StandardCharsets.UTF_8); return file; }
    private static String hash(Path file) throws Exception { return CatalogSourceReader.sha256(Files.readAllBytes(file)); }
}
