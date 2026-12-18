START TRANSACTION;
SET @epoch=FROM_UNIXTIME(%d);
INSERT INTO activity(publisher_id,name,type,status,open_time,close_time)
SELECT MIN(id),'Runner ticket fixture','PAID','PUBLISHED',@epoch-INTERVAL 3 DAY,@epoch+INTERVAL 1 DAY
FROM app_user WHERE role='PUBLISHER';
INSERT INTO activity_session(activity_id,start_time,end_time,capacity,status,max_tickets_per_user,seat_mode)
VALUES(LAST_INSERT_ID(),@epoch+INTERVAL 20 DAY,@epoch+INTERVAL 21 DAY,2,'SCHEDULED',2,'AUTO_ASSIGN');
SET @sid=LAST_INSERT_ID();
INSERT INTO session_zone(session_id,name,zone_type,price,total_amount,remains_amount)
VALUES(@sid,'Runner seats','PAID',100.00,2,2);
SET @zid=LAST_INSERT_ID();
INSERT INTO session_seat(zone_id,row_no,seat_no,allocation_priority) VALUES(@zid,1,1,1),(@zid,1,2,2);
COMMIT;
SELECT @sid,@zid;
