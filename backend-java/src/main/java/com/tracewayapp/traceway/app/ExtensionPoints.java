package com.tracewayapp.traceway.app;

import com.tracewayapp.traceway.accounts.AccountHooks;
import com.tracewayapp.traceway.alerting.AlertHooks;
import com.tracewayapp.traceway.auth.Access;
import com.tracewayapp.traceway.auth.AppAuth;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.email.EmailService;
import com.tracewayapp.traceway.ingest.IngestPermissions;
import com.tracewayapp.traceway.ingest.ReportHooks;
import com.tracewayapp.traceway.middleware.Transactional;
import com.tracewayapp.traceway.monitors.CheckLimit;
import com.tracewayapp.traceway.projects.ProjectHooks;

/** Where an extension hooks into the server, and what its own handlers need of it. */
public interface ExtensionPoints {
    App app();

    Db db();

    AppAuth auth();

    Access access();

    Transactional transactional();

    ProjectHooks projects();

    AccountHooks accounts();

    IngestPermissions ingestPermissions();

    ReportHooks reports();

    AlertHooks alerts();

    CheckLimit checks();

    EmailService email();
}
