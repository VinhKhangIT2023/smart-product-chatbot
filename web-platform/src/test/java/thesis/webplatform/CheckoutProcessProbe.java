package thesis.webplatform;

import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import tools.jackson.databind.ObjectMapper;
import thesis.webplatform.checkout.*;
import static org.assertj.core.api.Assertions.*;

/** Test-only packaged process probe. Credentials and HTTP bodies remain in memory. */
final class CheckoutProcessProbe {
    static Map<String,Object> run(ObjectMapper json,String email,String password,CheckoutInput input,CheckoutService.OrderView expected,int round)throws Exception{
        return run(json,email,password,input,expected,round,null);
    }
    static Map<String,Object> run(ObjectMapper json,String email,String password,CheckoutInput input,CheckoutService.OrderView expected,int round,String reAddKey)throws Exception{
        Path root=Path.of("").toAbsolutePath(),jar=root.resolve("target/web-platform-0.0.1-SNAPSHOT.jar");
        Path log=Files.createTempFile(root.resolve("tmp"),"w15-process-"+round+"-",".txt");
        String locations="classpath:db/migration,filesystem:"+root.resolve("src/test/resources/db/test-migration").toString().replace('\\','/');
        Process process=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java.exe").toString(),"-jar",jar.toString(),"--server.port=0","--spring.profiles.active=db-test","--thesis.payment.expiry-enabled=false","--spring.flyway.locations="+locations).directory(root.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        var proof=new LinkedHashMap<String,Object>();proof.put("round",round);proof.put("pid",process.pid());proof.put("startup_log",root.relativize(log).toString());
        try{
            int port=0;for(int i=0;i<100;i++){if(!process.isAlive())throw new IllegalStateException("Synthetic process exited.");var matcher=Pattern.compile("Tomcat started on port (\\d+)").matcher(Files.readString(log));if(matcher.find()){port=Integer.parseInt(matcher.group(1));break;}Thread.sleep(300);}
            assertThat(port).isPositive();String base="http://127.0.0.1:"+port;
            var cookies=new CookieManager(null,CookiePolicy.ACCEPT_ALL);var http=HttpClient.newBuilder().cookieHandler(cookies).connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER).build();
            var login=send(http,base+"/auth/login","GET",null,null);assertThat(login.statusCode()).isEqualTo(200);
            var token=Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"").matcher(login.body());assertThat(token.find()).isTrue();
            String form="email="+encode(email)+"&password="+encode(password)+"&_csrf="+encode(token.group(1));
            var logged=send(http,base+"/auth/login","POST",form,"application/x-www-form-urlencoded");assertThat(logged.statusCode()).isEqualTo(302);
            var page=send(http,base+"/checkout","GET",null,null);assertThat(page.statusCode()).isEqualTo(200);assertThat(page.body()).contains("Xác nhận đơn demo").doesNotContain("th:content=");
            var csrf=Pattern.compile("name=\"checkout-csrf\"[^>]*content=\"([^\"]+)\"").matcher(page.body());assertThat(csrf.find()).isTrue();
            String body=json.writeValueAsString(Map.of("checkout_key",input.checkoutKey(),"cart_version",input.cartVersion(),"quote_id",input.quoteId(),"recipient_name",input.recipientName(),"recipient_phone",input.recipientPhone(),"recipient_address",input.recipientAddress()));
            var request=HttpRequest.newBuilder(URI.create(base+"/api/checkouts")).timeout(Duration.ofSeconds(10)).header("Content-Type","application/json").header("X-CSRF-TOKEN",csrf.group(1)).POST(HttpRequest.BodyPublishers.ofString(body)).build();
            var response=http.send(request,HttpResponse.BodyHandlers.ofString());assertThat(response.statusCode()).isEqualTo(200);var data=json.readTree(response.body()).path("data");
            assertThat(data.path("order_id").asString()).isEqualTo(expected.order_id());assertThat(data.path("amount_vnd").asString()).isEqualTo(expected.amount_vnd());assertThat(data.path("payment_state").asString()).isEqualTo(expected.payment_state());assertThat(data.path("payment_url").isNull()).isTrue();
            proof.put("login",302);proof.put("checkout_page",200);proof.put("receipt_replay",200);proof.put("snapshot_same",true);proof.put("payment_state",expected.payment_state());proof.put("gateway_url_absent",true);proof.put("result","PASS");
            if(reAddKey!=null){
                var detailPage=send(http,base+"/account/orders/"+expected.order_id(),"GET",null,null);assertThat(detailPage.statusCode()).isEqualTo(200);assertThat(detailPage.body()).contains("Chi tiết đơn demo").doesNotContain("th:content=");
                var orderCsrf=Pattern.compile("name=\"orders-csrf\"[^>]*content=\"([^\"]+)\"").matcher(detailPage.body());assertThat(orderCsrf.find()).isTrue();
                var listed=send(http,base+"/api/orders","GET",null,null);assertThat(listed.statusCode()).isEqualTo(200);assertThat(json.readTree(listed.body()).path("data").path("total").asString()).isEqualTo("1");
                var detail=send(http,base+"/api/orders/"+expected.order_id(),"GET",null,null);assertThat(detail.statusCode()).isEqualTo(200);assertThat(json.readTree(detail.body()).path("data").path("order").path("amount_vnd").asString()).isEqualTo(expected.amount_vnd());
                var reAddRequest=HttpRequest.newBuilder(URI.create(base+"/api/orders/"+expected.order_id()+"/re-add-to-cart")).timeout(Duration.ofSeconds(10)).header("Content-Type","application/json").header("X-CSRF-TOKEN",orderCsrf.group(1)).POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of("operation_key",reAddKey)))).build();
                var reAdded=http.send(reAddRequest,HttpResponse.BodyHandlers.ofString());assertThat(reAdded.statusCode()).isEqualTo(200);var reAddData=json.readTree(reAdded.body()).path("data");assertThat(reAddData.path("cart").path("items").get(0).path("quantity").asString()).isEqualTo("2");
                proof.put("order_page",200);proof.put("own_list",200);proof.put("own_detail",200);proof.put("readd",200);proof.put("readd_quantity","2");proof.put("readd_receipt_cart_version",reAddData.path("receipt").path("cart_version").asString());
            }
        }finally{
            if(process.isAlive()){process.destroy();if(!process.waitFor(10,TimeUnit.SECONDS)){process.destroyForcibly();process.waitFor(10,TimeUnit.SECONDS);}}
            assertThat(process.isAlive()).isFalse();proof.put("own_process_stopped",true);
        }
        return proof;
    }
    private static HttpResponse<String> send(HttpClient client,String url,String method,String body,String content)throws Exception{var request=HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10));if(content!=null)request.header("Content-Type",content);request.method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(body));return client.send(request.build(),HttpResponse.BodyHandlers.ofString());}
    private static String encode(String value){return URLEncoder.encode(value,StandardCharsets.UTF_8);}
}
