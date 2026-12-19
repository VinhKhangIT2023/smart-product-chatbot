package thesis.webplatform.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import java.sql.SQLException;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "spring.flyway.enabled", matchIfMissing = true)
public class MySqlMigrationConfig {
    @Bean
    FlywayMigrationStrategy guardedMigration(Environment environment,
            @Value("${spring.datasource.url}") String runtimeUrl,
            @Value("${spring.flyway.url}") String migrationUrl,
            @Value("${thesis.database.expected-server-uuid}") String expectedServerUuid) {
        boolean test = environment.matchesProfiles("db-test");
        boolean staging = environment.matchesProfiles("aiu-staging");
        boolean rehearsal = environment.matchesProfiles("aiu07-rehearsal");
        boolean demo = environment.matchesProfiles("aiu07-demo");
        if((test?1:0)+(staging?1:0)+(rehearsal?1:0)+(demo?1:0)>1)throw new IllegalStateException("Conflicting database profiles");
        return flyway -> {
            if(rehearsal){MySqlTargetGuard.checkRehearsalUrl(runtimeUrl);MySqlTargetGuard.checkRehearsalUrl(migrationUrl);}
            else if(staging){MySqlTargetGuard.checkStagingUrl(runtimeUrl);MySqlTargetGuard.checkStagingUrl(migrationUrl);}
            else{MySqlTargetGuard.checkUrl(runtimeUrl, test);MySqlTargetGuard.checkUrl(migrationUrl, test);}
            try (var connection = flyway.getConfiguration().getDataSource().getConnection()) {
                // Boot supplies a DataSource; Flyway's configuration URL may therefore be null.
                // Check the driver's actual connection as well as the declared URL before DDL.
                if(rehearsal || demo){
                    if(rehearsal){MySqlTargetGuard.checkRehearsalUrl(connection.getMetaData().getURL());MySqlTargetGuard.checkRehearsalConnection(connection,expectedServerUuid);}
                    else{MySqlTargetGuard.checkUrl(connection.getMetaData().getURL(),false);MySqlTargetGuard.checkConnection(connection,expectedServerUuid,false);}
                    try(var statement=connection.createStatement();var row=statement.executeQuery("SELECT version,success FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1")){
                        if(!row.next()||!"18".equals(row.getString(1))||!row.getBoolean(2))throw new IllegalStateException("AIU07 requires the reviewed V18 schema before migration.");
                    }
                    try(var statement=connection.createStatement();var row=statement.executeQuery("SELECT COUNT(*) FROM information_schema.TABLE_CONSTRAINTS WHERE CONSTRAINT_SCHEMA=DATABASE() AND CONSTRAINT_TYPE='CHECK' AND ((TABLE_NAME='chat_turns' AND CONSTRAINT_NAME IN ('chat_turns_chk_4','chat_turns_chk_7')) OR (TABLE_NAME='turn_recommendations' AND CONSTRAINT_NAME='turn_recommendations_chk_5'))")){
                        if(!row.next()||row.getInt(1)!=3)throw new IllegalStateException("AIU07 source check constraints differ; inspect before DDL.");
                    }
                }
                else if(staging){MySqlTargetGuard.checkStagingUrl(connection.getMetaData().getURL());MySqlTargetGuard.checkStagingConnection(connection,expectedServerUuid);}
                else{MySqlTargetGuard.checkUrl(connection.getMetaData().getURL(), test);MySqlTargetGuard.checkConnection(connection, expectedServerUuid, test);}
            } catch (SQLException ex) {
                // SQLState aids diagnosis without logging connection strings or secret properties.
                throw new IllegalStateException("Database pre-migration check failed (SQLState " + ex.getSQLState() + ").");
            }
            flyway.migrate();
        };
    }
}
