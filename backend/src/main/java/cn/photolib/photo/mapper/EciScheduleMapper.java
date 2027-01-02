package cn.photolib.photo.mapper;

import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

public interface EciScheduleMapper {
    @Select("SELECT paused FROM eci_schedule WHERE id = 1")
    boolean paused();

    @Select("SELECT pending_until_ms FROM eci_schedule WHERE id = 1")
    long pendingUntil();

    @Update("UPDATE eci_schedule SET paused = #{paused} WHERE id = 1")
    void setPaused(boolean paused);

    @Update("UPDATE eci_schedule SET pending_until_ms = #{until} WHERE id = 1")
    void setPendingUntil(long until);
}
