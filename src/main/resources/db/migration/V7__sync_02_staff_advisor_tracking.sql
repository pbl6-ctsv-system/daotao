-- DAOTAO-M1 (SYNC-02): Enable Change Tracking for staff (HoSoCanBo), class-advisors and class-officers.
SET NOCOUNT ON;
SET XACT_ABORT ON;

IF (SELECT snapshot_isolation_state FROM sys.databases WHERE database_id = DB_ID()) <> 1
    OR CHANGE_TRACKING_CURRENT_VERSION() IS NULL
    THROW 51303, N'SIS SNAPSHOT/CT prerequisite missing before enabling staff/class-advisors/class-officers tracking.', 1;

IF NOT EXISTS (SELECT 1 FROM sys.change_tracking_tables WHERE object_id = OBJECT_ID(N'dbo.HoSoCanBo'))
    ALTER TABLE [dbo].[HoSoCanBo] ENABLE CHANGE_TRACKING WITH (TRACK_COLUMNS_UPDATED = OFF);

IF NOT EXISTS (SELECT 1 FROM sys.change_tracking_tables WHERE object_id = OBJECT_ID(N'dbo.CVHT_GV'))
    ALTER TABLE [dbo].[CVHT_GV] ENABLE CHANGE_TRACKING WITH (TRACK_COLUMNS_UPDATED = OFF);

IF NOT EXISTS (SELECT 1 FROM sys.change_tracking_tables WHERE object_id = OBJECT_ID(N'dbo.PhanCongLop'))
    ALTER TABLE dbo.PhanCongLop ENABLE CHANGE_TRACKING WITH (TRACK_COLUMNS_UPDATED = OFF);
