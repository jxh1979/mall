package com.complex.platform.amusement;

// 文件版本：V0.01

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

/** 第十八批 CV 段第 443 条 443-R1：游乐巡检到期作业每轮补记设备停运与停用事件；未注入记录器（单测）即不记。 */
class AmusementInspectionTaskJobTests {

    @Test
    void eachRoundSyncsDeviceStopEventsOnlyWhenTheRecorderIsWired() {
        Instant now = Instant.parse("2026-11-24T02:00:00Z");
        AmusementService service = mock(AmusementService.class);
        AmusementDeviceStopEventRecorder recorder = mock(AmusementDeviceStopEventRecorder.class);
        AmusementInspectionTaskJob job = new AmusementInspectionTaskJob(service, Clock.fixed(now, ZoneOffset.UTC));

        job.scheduledGenerateDueTasks();
        job.stopEvents = recorder;
        job.scheduledGenerateDueTasks();

        verify(service, times(2)).generateDueInspectionTasks(now);
        verify(recorder, times(1)).sync(now);
    }
}
