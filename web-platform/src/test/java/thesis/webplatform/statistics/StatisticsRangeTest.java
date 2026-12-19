package thesis.webplatform.statistics;

import java.time.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class StatisticsRangeTest {
    @Test void leapDayAndExclusiveUtcBoundary(){var range=StatisticsRange.parse("2024-02-29","2024-03-01");assertThat(range.start()).isEqualTo(LocalDateTime.of(2024,2,29,0,0));assertThat(range.end()).isEqualTo(LocalDateTime.of(2024,3,2,0,0));}
    @Test void maximumIncludes366Days(){assertThat(StatisticsRange.parse("2024-01-01","2024-12-31").end()).isEqualTo(LocalDateTime.of(2025,1,1,0,0));invalid("2024-01-01","2025-01-01");}
    @Test void rejectsNormalizationInvalidCalendarAndReversedDates(){for(String value:new String[]{"2023-02-29","2024-2-01"," 2024-01-01","2024-01-01Z","2024-13-01","0999-01-01","+2024-01-01"})invalid(value,"2024-12-31");invalid("2024-01-02","2024-01-01");}
    @Test void supportedSqlYearsAndNull(){assertThat(StatisticsRange.parse("1000-01-01","1000-01-01")).isNotNull();assertThat(StatisticsRange.parse("9998-12-31","9998-12-31").end()).isEqualTo(LocalDateTime.of(9999,1,1,0,0));invalid("9999-01-01","9999-01-01");invalid(null,"2024-01-01");}
    private void invalid(String from,String to){assertThatThrownBy(()->StatisticsRange.parse(from,to)).isInstanceOfSatisfying(StatisticsRequestException.class,e->{assertThat(e.status()).isEqualTo(422);assertThat(e.code()).isEqualTo("INVALID_STATISTICS_RANGE");});}
}
