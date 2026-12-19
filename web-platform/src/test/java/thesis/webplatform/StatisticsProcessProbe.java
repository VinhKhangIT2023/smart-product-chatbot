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
import static org.assertj.core.api.Assertions.*;

/** Packaged ADMIN HTTP probe using only synthetic credentials, kept in memory. */
final class StatisticsProcessProbe {
    static Map<String,Object> run(ObjectMapper json,String email,String password,int round)throws Exception{
        Path root=Path.of("").toAbsolutePath(),jar=root.resolve("target/web-platform-0.0.1-SNAPSHOT.jar");
        Path log=Files.createTempFile(root.resolve("tmp"),"w18-process-"+round+"-",".txt");
        String locations="classpath:db/migration,filesystem:"+root.resolve("src/test/resources/db/test-migration").toString().replace('\\','/');
        Process process=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java.exe").toString(),"-jar",jar.toString(),"--server.port=0","--spring.profiles.active=db-test","--thesis.payment.expiry-enabled=false","--spring.flyway.locations="+locations).directory(root.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        var proof=new LinkedHashMap<String,Object>();proof.put("round",round);proof.put("pid",process.pid());proof.put("startup_log",root.relativize(log).toString());
        try{
            int port=0;for(int i=0;i<100;i++){if(!process.isAlive())throw new IllegalStateException("Synthetic stats process exited.");var matcher=Pattern.compile("Tomcat started on port (\\d+)").matcher(Files.readString(log));if(matcher.find()){port=Integer.parseInt(matcher.group(1));break;}Thread.sleep(300);}
            assertThat(port).isPositive();String base="http://127.0.0.1:"+port;
            var http=HttpClient.newBuilder().cookieHandler(new CookieManager(null,CookiePolicy.ACCEPT_ALL)).connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER).build();
            var login=get(http,base+"/auth/login");assertThat(login.statusCode()).isEqualTo(200);var csrf=Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"").matcher(login.body());assertThat(csrf.find()).isTrue();
            String form="email="+encode(email)+"&password="+encode(password)+"&_csrf="+encode(csrf.group(1));
            var logged=http.send(HttpRequest.newBuilder(URI.create(base+"/auth/login")).timeout(Duration.ofSeconds(10)).header("Content-Type","application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString(form)).build(),HttpResponse.BodyHandlers.ofString());assertThat(logged.statusCode()).isEqualTo(302);
            var page=get(http,base+"/admin/statistics");assertThat(page.statusCode()).isEqualTo(200);assertThat(page.headers().firstValue("Cache-Control")).contains("no-store");assertThat(page.body()).contains("Thống kê tư vấn","/js/statistics.js").doesNotContain("th:src=",email);
            var script=get(http,base+"/js/statistics.js");assertThat(script.statusCode()).isEqualTo(200);assertThat(script.body()).isEqualTo(Files.readString(root.resolve("src/main/resources/static/js/statistics.js")));
            var response=get(http,base+"/api/admin/statistics?from=2000-02-29&to=2000-02-29");assertThat(response.statusCode()).isEqualTo(200);assertThat(response.headers().firstValue("Cache-Control")).contains("no-store");
            var data=json.readTree(response.body()).path("data");assertThat(data.path("chat").path("turns_received").asString()).isEqualTo("1");assertThat(data.path("timing").path("completed").path("median_ms").asString()).isEqualTo("25");assertThat(data.path("feedback").path("suitable_ratio").isNull()).isTrue();
            assertThat(response.body()).doesNotContain("Synthetic private",email,"recipient_","slots_json","account_id");proof.put("login",302);proof.put("admin_html",200);proof.put("script_matches_source",true);proof.put("api",200);proof.put("turns","1");proof.put("median_ms","25");proof.put("no_feedback_na",true);proof.put("no_private_content",true);proof.put("result","PASS");
        }finally{if(process.isAlive()){process.destroy();if(!process.waitFor(10,TimeUnit.SECONDS)){process.destroyForcibly();process.waitFor(10,TimeUnit.SECONDS);}}assertThat(process.isAlive()).isFalse();proof.put("own_process_stopped",true);}
        return proof;
    }
    private static HttpResponse<String> get(HttpClient client,String url)throws Exception{return client.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10)).GET().build(),HttpResponse.BodyHandlers.ofString());}
    private static String encode(String value){return URLEncoder.encode(value,StandardCharsets.UTF_8);}
}
