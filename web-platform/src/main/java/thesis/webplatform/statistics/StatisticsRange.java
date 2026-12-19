package thesis.webplatform.statistics;

import java.time.*;
import java.time.temporal.ChronoUnit;

/** Inclusive UTC calendar dates; SQL uses an exclusive next-day boundary. */
public record StatisticsRange(LocalDate from,LocalDate to) {
    public StatisticsRange {
        if(from==null||to==null||from.getYear()<1000||to.getYear()>9998||to.isBefore(from)||ChronoUnit.DAYS.between(from,to)>=366)throw invalid();
    }
    public static StatisticsRange parse(String from,String to){
        try {
            if(from==null||to==null||!from.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")||!to.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}"))throw invalid();
            return new StatisticsRange(LocalDate.parse(from),LocalDate.parse(to));
        }catch(DateTimeException e){throw invalid();}
    }
    public LocalDateTime start(){return from.atStartOfDay();}
    public LocalDateTime end(){return to.plusDays(1).atStartOfDay();}
    public static StatisticsRequestException invalid(){return new StatisticsRequestException(422,"INVALID_STATISTICS_RANGE","Cần hai ngày UTC hợp lệ, từ trước hoặc bằng đến, tối đa 366 ngày.");}
}
