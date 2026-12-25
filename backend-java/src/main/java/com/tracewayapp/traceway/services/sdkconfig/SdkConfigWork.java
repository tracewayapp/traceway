package com.tracewayapp.traceway.services.sdkconfig;

import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.Dialect;
import com.tracewayapp.traceway.lifecycle.BackgroundWork;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Component;

/** Stores how far captures got, and follows rule changes of other replicas. */
@Component
class SdkConfigWork extends BackgroundWork {
    private final CaptureProgressRecorder captureProgressRecorder;
    private final SdkConfigCache sdkConfigCache;
    private final Db db;
    private final List<Thread> threads = new ArrayList<>();

    SdkConfigWork(CaptureProgressRecorder captureProgressRecorder, SdkConfigCache sdkConfigCache, Db db) {
        this.captureProgressRecorder = captureProgressRecorder;
        this.sdkConfigCache = sdkConfigCache;
        this.db = db;
    }

    @Override
    protected void begin() {
        threads.add(captureProgressRecorder.start());
        if (db.mainDialect() == Dialect.POSTGRES) {
            threads.add(sdkConfigCache.listen());
        }
    }

    @Override
    protected void end() {
        threads.forEach(Thread::interrupt);
    }
}
