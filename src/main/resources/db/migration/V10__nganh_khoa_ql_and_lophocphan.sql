-- Add Nganh.KhoaQLID (PA-2 faculty ownership) and dbo.LopHocPhan (SHCN course sections) with Change Tracking.
SET NOCOUNT ON;
SET XACT_ABORT ON;

IF COL_LENGTH(N'dbo.Nganh', N'KhoaQLID') IS NULL
    ALTER TABLE dbo.[Nganh] ADD [KhoaQLID] bigint NULL;
GO

IF NOT EXISTS (SELECT 1 FROM sys.foreign_keys WHERE name = N'fk_Nganh_KhoaQLID' AND parent_object_id = OBJECT_ID(N'dbo.Nganh'))
    ALTER TABLE dbo.[Nganh] WITH CHECK
        ADD CONSTRAINT [fk_Nganh_KhoaQLID] FOREIGN KEY ([KhoaQLID])
        REFERENCES dbo.[DonVi] ([ID]) ON DELETE NO ACTION ON UPDATE NO ACTION;

IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'ix_Nganh_KhoaQLID' AND object_id = OBJECT_ID(N'dbo.Nganh'))
    CREATE NONCLUSTERED INDEX [ix_Nganh_KhoaQLID] ON dbo.[Nganh] ([KhoaQLID]);
GO

CREATE TABLE dbo.[LopHocPhan] (
    [ID] bigint IDENTITY(1,1) NOT NULL CONSTRAINT [pk_LopHocPhan] PRIMARY KEY CLUSTERED,
    [MaLopHP] varchar(128) NOT NULL,
    [TenLopHP] nvarchar(300) NULL,
    [KeHoachID] bigint NOT NULL,
    [HoSoCanBoID] bigint NULL,
    [HocPhanID] bigint NULL,
    [NgayCapNhat] datetimeoffset(7) NOT NULL CONSTRAINT [df_LopHocPhan_NgayCapNhat] DEFAULT (TODATETIMEOFFSET(SYSUTCDATETIME(), '+00:00')),
    [DuLieuGoc] nvarchar(max) NULL,
    CONSTRAINT [ck_LopHocPhan_id] CHECK ([ID] > 0),
    CONSTRAINT [uq_LopHocPhan_MaLopHP] UNIQUE ([MaLopHP]),
    CONSTRAINT [ck_LopHocPhan_MaLopHP_nonblank] CHECK (LEN(TRIM(CHAR(9)+CHAR(10)+CHAR(11)+CHAR(12)+CHAR(13)+' ' FROM [MaLopHP])) >= 11),
    CONSTRAINT [ck_LopHocPhan_DuLieuGoc_json] CHECK ([DuLieuGoc] IS NULL OR ISJSON([DuLieuGoc]) = 1),
    CONSTRAINT [fk_LopHocPhan_KeHoachID] FOREIGN KEY ([KeHoachID]) REFERENCES dbo.[KeHoach] ([ID]) ON DELETE NO ACTION ON UPDATE NO ACTION,
    CONSTRAINT [fk_LopHocPhan_HoSoCanBoID] FOREIGN KEY ([HoSoCanBoID]) REFERENCES dbo.[HoSoCanBo] ([ID]) ON DELETE NO ACTION ON UPDATE NO ACTION,
    CONSTRAINT [fk_LopHocPhan_HocPhanID] FOREIGN KEY ([HocPhanID]) REFERENCES dbo.[HocPhan] ([ID]) ON DELETE NO ACTION ON UPDATE NO ACTION
);

CREATE NONCLUSTERED INDEX [ix_LopHocPhan_KeHoach_CanBo]
    ON dbo.[LopHocPhan] ([KeHoachID], [HoSoCanBoID]) INCLUDE ([MaLopHP]);
CREATE NONCLUSTERED INDEX [ix_LopHocPhan_HocPhanID]
    ON dbo.[LopHocPhan] ([HocPhanID]);

IF (SELECT snapshot_isolation_state FROM sys.databases WHERE database_id = DB_ID()) <> 1
    OR CHANGE_TRACKING_CURRENT_VERSION() IS NULL
    THROW 51305, N'SIS SNAPSHOT/CT prerequisite missing for LopHocPhan.', 1;
ALTER TABLE dbo.[LopHocPhan] ENABLE CHANGE_TRACKING WITH (TRACK_COLUMNS_UPDATED = OFF);
GO
