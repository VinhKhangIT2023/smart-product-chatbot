package thesis.webplatform.catalog.admin;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.*;
import tools.jackson.databind.JsonNode;
import thesis.webplatform.catalog.CatalogSourceReader;

final class CatalogProductInput {
    static final List<String> RAW=List.of("brand","color_raw","material","product_dimensions_raw","size_raw","style","features");
    record Media(String assetId,String url,int position) {}
    record Draft(String title,String categoryId,String description,String mode,BigDecimal usd,BigDecimal fixed,Map<String,String> attributes,List<Media> media) {}
    record Create(String key,long stock,Draft draft) {}
    record Edit(long expected,Draft draft) {}
    private CatalogProductInput() {}
    static void shape(JsonNode body,boolean create){
        var allowed=new HashSet<>(List.of("title","category_id","description","pricing_mode","source_price_usd","fixed_price_vnd","attributes","media"));allowed.add(create?"operation_key":"expected_revision");if(create)allowed.add("initial_stock");
        if(body==null||!body.isObject()||body.properties().stream().anyMatch(e->!allowed.contains(e.getKey())))throw CatalogAdminReadService.invalid();
        if(create){CatalogAdminAuthorization.uuid(string(body.get("operation_key")));number(body.get("initial_stock"),false);}
        else number(body.get("expected_revision"),true);
        if(body.has("attributes")){
            var attrs=body.get("attributes");if(!attrs.isObject()||attrs.properties().stream().anyMatch(e->!RAW.contains(e.getKey())))throw CatalogAdminReadService.invalid();
            attrs.properties().forEach(e->text(e.getValue(),65535,false));
        }
        if(body.has("media"))media(body.get("media"));
    }
    static Create create(JsonNode body){shape(body,true);return new Create(string(body.get("operation_key")),number(body.get("initial_stock"),false),draft(body,null));}
    static Edit edit(JsonNode body,CatalogAdminReadService.Detail old){shape(body,false);return new Edit(number(body.get("expected_revision"),true),draft(body,old));}
    private static Draft draft(JsonNode body,CatalogAdminReadService.Detail old){
        String title=body.has("title")?string(body.get("title")):old==null?null:old.product().title();
        if(title==null)throw CatalogAdminReadService.invalid();if(body.has("title"))title=title.strip();if(title.isBlank()||title.codePointCount(0,title.length())>600||title.codePoints().anyMatch(c->Character.isISOControl(c)||surrogate(c)))throw CatalogAdminReadService.invalid();
        String category=body.has("category_id")?string(body.get("category_id")):old==null?null:old.product().category_id();CatalogAdminAuthorization.uuid(category);
        String mode=body.has("pricing_mode")?string(body.get("pricing_mode")):old==null?null:old.product().pricing_mode();if(mode==null||!Set.of("USD_DERIVED","FIXED_VND").contains(mode))throw CatalogAdminReadService.invalid();
        if(old!=null&&!mode.equals(old.product().pricing_mode())&&!body.has(mode.equals("USD_DERIVED")?"source_price_usd":"fixed_price_vnd"))throw CatalogAdminReadService.invalid();
        BigDecimal usd=body.has("source_price_usd")?price(body.get("source_price_usd"),true):old==null||old.product().source_price_usd()==null?null:new BigDecimal(old.product().source_price_usd()).stripTrailingZeros();
        BigDecimal fixed=body.has("fixed_price_vnd")?price(body.get("fixed_price_vnd"),false):old==null||old.product().fixed_price_vnd()==null?null:new BigDecimal(old.product().fixed_price_vnd()).stripTrailingZeros();
        if(mode.equals("USD_DERIVED")){if(usd==null||body.has("fixed_price_vnd")&&!body.get("fixed_price_vnd").isNull())throw CatalogAdminReadService.invalid();fixed=null;}
        else if(fixed==null)throw CatalogAdminReadService.invalid();
        String description=body.has("description")?text(body.get("description"),20000,true):old==null?null:old.description();
        var attributes=new LinkedHashMap<String,String>();for(String key:RAW)attributes.put(key,old==null||old.attributes().path(key).isNull()||old.attributes().path(key).isMissingNode()?null:old.attributes().path(key).asString());
        if(body.has("attributes"))body.get("attributes").properties().forEach(e->attributes.put(e.getKey(),text(e.getValue(),65535,false)));
        var images=body.has("media")?media(body.get("media")):old==null?List.<Media>of():old.media().stream().map(m->new Media(m.asset_id(),m.external_https_url(),m.position())).toList();
        return new Draft(title,category,description,mode,usd,fixed,Collections.unmodifiableMap(attributes),List.copyOf(images));
    }
    static List<Media> media(JsonNode node){
        if(node==null||!node.isArray()||node.size()>10)throw CatalogAdminReadService.invalid();var result=new ArrayList<Media>();var positions=new HashSet<Integer>();
        for(var item:node){
            if(!item.isObject()||item.properties().stream().anyMatch(e->!Set.of("asset_id","external_https_url","position").contains(e.getKey())))throw CatalogAdminReadService.invalid();
            long position=number(item.get("position"),false);if(position>9||!positions.add((int)position))throw CatalogAdminReadService.invalid();
            String asset=item.has("asset_id")&&!item.get("asset_id").isNull()?string(item.get("asset_id")):null,url=item.has("external_https_url")&&!item.get("external_https_url").isNull()?string(item.get("external_https_url")):null;
            if((asset==null)==(url==null))throw CatalogAdminReadService.invalid();if(asset!=null)CatalogAdminAuthorization.uuid(asset);
            if(url!=null&&(url.getBytes(StandardCharsets.UTF_8).length>4096||!CatalogSourceReader.safeHttps(url)))throw CatalogAdminReadService.invalid();result.add(new Media(asset,url,(int)position));
        }
        result.sort(Comparator.comparingInt(Media::position));return List.copyOf(result);
    }
    static long number(JsonNode value,boolean positive){if(value==null||!value.isIntegralNumber()||!value.canConvertToLong()||value.asLong()<(positive?1:0))throw CatalogAdminReadService.invalid();return value.asLong();}
    static String string(JsonNode node){if(node==null||!node.isString())throw CatalogAdminReadService.invalid();return node.asString();}
    private static BigDecimal price(JsonNode value,boolean usd){
        if(value==null||value.isNull())return null;String text=string(value);
        if(!text.matches(usd?"[0-9]{1,12}(?:\\.[0-9]{1,12})?":"[0-9]{1,20}"))throw CatalogAdminReadService.invalid();var result=new BigDecimal(text).stripTrailingZeros();if(result.signum()<=0)throw CatalogAdminReadService.invalid();return result;
    }
    private static String text(JsonNode node,int limit,boolean description){
        if(node==null||node.isNull())return null;String value=string(node);if(value.codePoints().anyMatch(c->c==0||surrogate(c))||(description?value.codePointCount(0,value.length())>limit:value.getBytes(StandardCharsets.UTF_8).length>limit))throw CatalogAdminReadService.invalid();return value;
    }
    private static boolean surrogate(int c){return c>=0xd800&&c<=0xdfff;}
}
