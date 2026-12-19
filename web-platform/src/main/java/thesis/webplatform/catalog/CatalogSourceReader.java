package thesis.webplatform.catalog;

import java.io.*;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.charset.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import org.apache.commons.csv.*;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

@Component
public class CatalogSourceReader {
    public static final List<String> HEADERS=List.of(("product_id,title,main_category,price,description,image_url,currency,category_path,leaf_category,brand,color,material,product_dimensions_raw,size_raw,style,features,details_json,embedding_text,has_valid_price,has_image_url,image_url_verified,source_file,source_row,color_raw,colors_json,color_status,color_rule,color_needs_review,size_dim1_cm,size_dim2_cm,size_source,size_confidence,size_status,size_needs_review,size_evidence,size_rule,size_basis,size_label,dq_flags").split(","));
    private static final int MAX_BYTES=256*1024*1024;
    private final ObjectMapper json;
    public CatalogSourceReader(ObjectMapper json) { this.json=json; }
    public record Product(String productId, String title, String description, String categoryPath,
                          BigDecimal priceUsd, String imageUrl, String attributesJson, String sourceLocator) {}
    public record Snapshot(String sha256, String artifactName, List<Product> products) {
        public Snapshot { products=List.copyOf(products); }
    }

    public Snapshot read(Path path, String expectedHash) {
        if (expectedHash==null || !expectedHash.matches("[0-9a-f]{64}")) fail("INVALID_EXPECTED_HASH",0);
        try {
            if (!Files.isRegularFile(path) || Files.size(path)>MAX_BYTES) fail("FILE_NOT_READABLE_OR_TOO_LARGE",0);
            // Hash and parse the same bytes, so a file changed during import cannot bypass the receipt.
            byte[] bytes;
            try (var stream=Files.newInputStream(path)) { bytes=stream.readNBytes(MAX_BYTES+1); }
            if (bytes.length>MAX_BYTES) fail("FILE_TOO_LARGE",0);
            String hash=sha256(bytes);
            if (!hash.equals(expectedHash)) fail("ARTIFACT_HASH_MISMATCH",0);
            var decoder=StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT);
            var format=CSVFormat.RFC4180.builder().setHeader().setSkipHeaderRecord(true)
                    .setDuplicateHeaderMode(DuplicateHeaderMode.DISALLOW).setIgnoreEmptyLines(false).get();
            var products=new ArrayList<Product>(); var ids=new HashSet<String>();
            try (var reader=new PushbackReader(new InputStreamReader(new ByteArrayInputStream(bytes),decoder),1)) {
                int first=reader.read(); if (first!=-1 && first!=0xfeff) reader.unread(first);
                try (var csv=format.parse(reader)) {
                    if (!csv.getHeaderNames().equals(HEADERS)) fail("SCHEMA_MISMATCH",1);
                    for (CSVRecord record:csv) {
                        long row=record.getRecordNumber()+1;
                        if (products.size()>=40000) fail("TOO_MANY_RECORDS",row);
                        if (record.size()!=HEADERS.size()) fail("ROW_WIDTH",row);
                        var attributes=new LinkedHashMap<String,String>();
                        for (String header:HEADERS) {
                            String value=record.get(header);
                            if (value.indexOf('\0')>=0 || value.getBytes(StandardCharsets.UTF_8).length>65535) fail("FIELD_STORAGE_LIMIT",row);
                            attributes.put(header,value.isEmpty() ? null : value);
                        }
                        String id=record.get("product_id"), title=record.get("title");
                        if (!id.matches("[A-Za-z0-9_-]{1,64}") || !ids.add(id)) fail("INVALID_OR_DUPLICATE_ID",row);
                        if (title.isBlank() || !record.get("currency").equals("USD")) fail("TITLE_OR_CURRENCY",row);
                        BigDecimal price=decimal(record.get("price"),row);
                        String category=canonicalCategory(record.get("category_path"),row);
                        String leaf=record.get("leaf_category").strip();
                        String last=category.contains(" > ") ? category.substring(category.lastIndexOf(" > ")+3) : category;
                        if (!leaf.equals(last)) fail("CATEGORY_LEAF_MISMATCH",row);
                        validateJson(record.get("details_json"),true,row);
                        validateJson(record.get("colors_json"),false,row);
                        for (String flag:List.of("has_valid_price","has_image_url","image_url_verified","color_needs_review","size_needs_review")) {
                            if (!record.get(flag).matches("[01]")) fail("INVALID_FLAG",row);
                        }
                        String image=optional(record.get("image_url"));
                        if (image!=null && !safeHttps(image)) fail("INVALID_IMAGE_URL",row);
                        String locator=record.get("source_file")+":"+record.get("source_row");
                        if (record.get("source_file").isBlank() || !record.get("source_row").matches("[0-9]+")) fail("SOURCE_LOCATOR",row);
                        products.add(new Product(id,title,optional(record.get("description")),category,price,image,
                                json.writeValueAsString(attributes),locator));
                    }
                }
            }
            if (products.isEmpty()) fail("EMPTY_ARTIFACT",0);
            return new Snapshot(hash,path.getFileName().toString(),products);
        } catch (CatalogImportException e) { throw e;
        } catch (IOException | RuntimeException e) { throw new CatalogImportException("MALFORMED_ARTIFACT",0); }
    }
    static BigDecimal decimal(String value,long row) {
        try {
            if (!value.matches("[0-9]+(?:\\.[0-9]+)?")) fail("PRICE_FORMAT",row);
            var number=new BigDecimal(value);
            if (number.signum()<=0 || Math.max(number.scale(),0)>12 || number.precision()-number.scale()>12) fail("PRICE_STORAGE_LIMIT",row);
            return number;
        } catch (NumberFormatException e) { throw new CatalogImportException("PRICE_FORMAT",row); }
    }
    static String canonicalCategory(String path,long row) {
        var parts=Arrays.stream(path.split(">",-1)).map(String::strip).toList();
        if (parts.size()>32 || parts.stream().anyMatch(x->x.isBlank() || x.codePointCount(0,x.length())>255)) fail("CATEGORY_PATH",row);
        return String.join(" > ",parts);
    }
    private void validateJson(String value,boolean object,long row) {
        if (value.isEmpty()) return;
        try (var parser=json.createParser(value)) {
            var node=json.readTree(parser);
            if (node==null || (object ? !node.isObject() : !node.isArray())) fail("JSON_CELL_TYPE",row);
            if (parser.nextToken()!=null) fail("INVALID_JSON_CELL",row);
        }
        catch (CatalogImportException e) { throw e; }
        catch (RuntimeException e) { throw new CatalogImportException("INVALID_JSON_CELL",row); }
    }
    public static boolean safeHttps(String value) {
        try { var uri=URI.create(value); return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost()!=null
                    && uri.getUserInfo()==null && uri.getFragment()==null; }
        catch (IllegalArgumentException e) { return false; }
    }
    public static String sha256(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException("SHA-256 unavailable"); }
    }
    private static String optional(String value) { return value.isEmpty() ? null : value; }
    private static void fail(String code,long row) { throw new CatalogImportException(code,row); }
}
