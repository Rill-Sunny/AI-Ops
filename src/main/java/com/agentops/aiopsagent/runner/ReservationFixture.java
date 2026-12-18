package com.agentops.aiopsagent.runner;

import com.agentops.aiopsagent.api.JsonSupport;
import tools.jackson.databind.JsonNode;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/** SQL is supplied only by the operator. All identifiers substituted below are typed database IDs. */
final class ReservationFixture {
    private final BoundedProcess process;
    private final String mysql;
    private String readerPassword;
    private final long userId;
    private final long epochSeconds;
    private long sessionId;

    ReservationFixture(BoundedProcess process, String mysql, long userId, long epochSeconds) {
        this.process = process;
        this.mysql = mysql;
        this.userId = userId;
        this.epochSeconds = epochSeconds;
    }
    String readerPassword() { return readerPassword; }
    void restore(String password,long session) { readerPassword=password; sessionId=session; }
    private long paidSessionId;
    private long paidZoneId;

    void paidIds(long session, long zone) { paidSessionId = session; paidZoneId = zone; }
    long paidSessionId() { return paidSessionId; }
    long paidZoneId() { return paidZoneId; }

    void preparePaid(String rootPassword) {
        String grants = """
                GRANT SELECT ON las.session_zone TO 'case_reader'@'localhost';
                GRANT SELECT ON las.session_seat TO 'case_reader'@'localhost';
                GRANT SELECT ON las.ticket TO 'case_reader'@'localhost';
                GRANT SELECT ON las.user_session_purchase TO 'case_reader'@'localhost';
                """;
        try (var in = getClass().getResourceAsStream("/runner/paid-session.sql")) {
            String sql = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).formatted(epochSeconds);
            String[] ids = query("root",rootPassword,grants+sql,10000,"PAID_FIXTURE_FAILED").split("\t");
            paidIds(Long.parseLong(ids[0]),Long.parseLong(ids[1]));
        } catch (java.io.IOException failure) { throw new PreparationFailure("PAID_FIXTURE_FAILED"); }
    }
    JsonNode reservationState(String path) {
        if(readerPassword==null || sessionId<=0) return JsonSupport.tree(Map.of());
        String target="";
        if(path.matches("/reservations/[1-9][0-9]{0,17}/cancel"))
            target=" AND reservation_id="+Long.parseLong(path.split("/")[2]);
        else if(!path.equals("/sessions/"+sessionId+"/reservations")) return JsonSupport.tree(Map.of());
        String sql="""
                SELECT JSON_OBJECT('userId',%d,'sessionId',%d,'count',COUNT(*),'active',
                    COALESCE(SUM(status='ACTIVE'),0),'maxId',COALESCE(MAX(reservation_id),0),'cancelled',COALESCE(SUM(status='CANCELLED'),0))
                FROM free_reservation WHERE session_id=%d AND user_id=%d
                """.formatted(userId,sessionId,sessionId,userId)+target;
        return JsonSupport.tree(query("case_reader",readerPassword,sql,5000,"CHECKPOINT_PROBE_FAILED"));
    }
    static boolean provesEffect(String path,JsonNode before,JsonNode after) {
        for(String field:List.of("count","active","cancelled","maxId","sessionId","userId"))
            if(!before.path(field).isNumber() || !after.path(field).isNumber()) return false;
        if(before.path("sessionId").asLong()<=0 || before.path("userId").asLong()<=0
                || before.path("sessionId").asLong()!=after.path("sessionId").asLong()
                || before.path("userId").asLong()!=after.path("userId").asLong()) return false;
        if(path.equals("/sessions/"+before.path("sessionId").asLong()+"/reservations"))
            return before.path("active").asInt()==0 && after.path("active").asInt()==1
                    && after.path("count").asLong()==before.path("count").asLong()+1 && after.path("maxId").asLong()>before.path("maxId").asLong()
                    && before.path("cancelled").asLong()==after.path("cancelled").asLong();
        return path.equals("/reservations/"+before.path("maxId").asLong()+"/cancel") && before.path("maxId").asLong()==after.path("maxId").asLong()
                && before.path("count").asInt()==1 && before.path("active").asInt()==1 && after.path("count").asInt()==1
                && after.path("active").asInt()==0 && after.path("cancelled").asInt()==1;
    }
    long prepare(String rootPassword, boolean needsSession) {
        String grants = """
            CREATE USER 'case_reader'@'localhost' IDENTIFIED BY RANDOM PASSWORD;
            GRANT SELECT(id,status,role) ON las.app_user TO 'case_reader'@'localhost';
            GRANT SELECT(activity_session_id,capacity) ON las.activity_session TO 'case_reader'@'localhost';
            GRANT SELECT ON las.free_session_quota TO 'case_reader'@'localhost';
            GRANT SELECT ON las.free_reservation TO 'case_reader'@'localhost';
            """;
        String[] account = query("root",rootPassword,grants,10000,"READER_SETUP_FAILED").split("\t",-1);
        if (account.length < 3 || !account[0].equals("case_reader")) throw new PreparationFailure("READER_SETUP_RESPONSE_INVALID");
        readerPassword = account[2];
        if (needsSession) {
            String sql = """
                START TRANSACTION;
                SET @fixture_time=FROM_UNIXTIME(%d);
                INSERT INTO activity(publisher_id,name,type,status,open_time,close_time)
                SELECT MIN(id),'Runner free session','FREE','PUBLISHED',@fixture_time-INTERVAL 1 DAY,@fixture_time+INTERVAL 1 DAY
                FROM app_user WHERE role='PUBLISHER';
                INSERT INTO activity_session(activity_id,start_time,end_time,capacity,status)
                VALUES(LAST_INSERT_ID(),@fixture_time+INTERVAL 2 DAY,@fixture_time+INTERVAL 3 DAY,1,'SCHEDULED');
                SELECT LAST_INSERT_ID();
                COMMIT;
                """.formatted(epochSeconds);
            sessionId = Long.parseLong(query("root",rootPassword,sql,10000,"SESSION_FIXTURE_FAILED"));
        }
        return sessionId;
    }

    JsonNode read(String id, long timeoutMs) {
        if (readerPassword == null) throw new PreparationFailure("DATABASE_READER_UNAVAILABLE");
        String sql = switch(id) {
            case "ticket-stock" -> """
                SELECT JSON_OBJECT('remaining',z.remains_amount,
                  'availableSeats',(SELECT COUNT(*) FROM session_seat WHERE zone_id=z.zone_id AND allocation_status='AVAILABLE'),
                  'validTickets',(SELECT COUNT(*) FROM ticket t JOIN session_seat s ON s.seat_id=t.seat_id
                                 WHERE s.zone_id=z.zone_id AND t.status='VALID'),
                  'buyerCount',COALESCE((SELECT valid_count FROM user_session_purchase WHERE user_id=%d AND session_id=%d),0))
                FROM session_zone z WHERE z.zone_id=%d
                """.formatted(userId,paidSessionId,paidZoneId);
            case "initial-user-state" -> "SELECT JSON_OBJECT('status',status,'role',role,'id',id) FROM app_user WHERE id=" + userId;
            case "reservation-balance" -> """
                SELECT JSON_OBJECT('capacity',COALESCE(q.capacity,s.capacity),'remaining',COALESCE(q.remaining,s.capacity),
                  'materialized',IF(q.session_id IS NULL,0,1),
                  'active',(SELECT COUNT(*) FROM free_reservation WHERE session_id=s.activity_session_id AND status='ACTIVE'),
                  'mine',(SELECT COUNT(*) FROM free_reservation WHERE session_id=s.activity_session_id AND user_id=%d AND status='ACTIVE'))
                FROM activity_session s LEFT JOIN free_session_quota q ON q.session_id=s.activity_session_id
                WHERE s.activity_session_id=%d AND (q.session_id IS NOT NULL OR NOT EXISTS
                  (SELECT 1 FROM free_reservation history WHERE history.session_id=s.activity_session_id))
                """.formatted(userId,sessionId);
            case "diagnostic-reservations" -> """
                SELECT JSON_OBJECT('active',COUNT(CASE WHEN status='ACTIVE' THEN 1 END),
                  'cancelled',COUNT(CASE WHEN status='CANCELLED' THEN 1 END))
                FROM free_reservation WHERE user_id=%d AND session_id=%d
                """.formatted(userId,sessionId);
            default -> throw new IllegalArgumentException("Unregistered probe");
        };
        String output = query("case_reader",readerPassword,sql,timeoutMs,"DATABASE_PROBE_FAILED");
        return output.isEmpty() ? JsonSupport.tree(Map.of()) : JsonSupport.tree(output);
    }
    private String query(String user,String password,String sql,long timeoutMs,String failureCode) {
        return process.require(List.of("docker","exec","-e","MYSQL_PWD",mysql,"mysql","--batch","--raw",
                "--skip-column-names","-u"+user,"las","-e",sql), Map.of("MYSQL_PWD",password),
                Duration.ofMillis(Math.min(10000,timeoutMs)),failureCode);
    }
}
