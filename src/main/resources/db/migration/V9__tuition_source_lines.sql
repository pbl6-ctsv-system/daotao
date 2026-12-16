-- Raw financial lines only. CTSV performs the SUM and 21 -> 20 mapping on full sync.
SET NOCOUNT ON;
SET XACT_ABORT ON;

CREATE TABLE dbo.HocPhiNop (
    ID bigint NOT NULL CONSTRAINT pk_HocPhiNop PRIMARY KEY,
    HoSoSVID bigint NOT NULL CONSTRAINT fk_HocPhiNop_student REFERENCES dbo.HoSoSV(ID),
    KeHoachID bigint NOT NULL CONSTRAINT fk_HocPhiNop_plan REFERENCES dbo.KeHoach(ID),
    MaHS nvarchar(128) NOT NULL,
    IDCode nvarchar(4) NOT NULL,
    HocPhiNop decimal(28,10) NULL,
    DuLieuGoc nvarchar(max) NULL,
    CONSTRAINT ck_HocPhiNop_id CHECK(ID > 0),
    CONSTRAINT ck_HocPhiNop_code CHECK(IDCode COLLATE Latin1_General_100_BIN2 LIKE '[0-9][0-9][12][01]'
        AND RIGHT(IDCode,2) IN ('10','20','21')),
    CONSTRAINT ck_HocPhiNop_raw CHECK(DuLieuGoc IS NULL OR ISJSON(DuLieuGoc)=1)
);
CREATE INDEX ix_HocPhiNop_student_plan ON dbo.HocPhiNop(HoSoSVID,KeHoachID);

CREATE TABLE dbo.HocPhiCanNop (
    ID bigint IDENTITY(1,1) NOT NULL CONSTRAINT pk_HocPhiCanNop PRIMARY KEY,
    IDGoc bigint NOT NULL,
    HoSoSVID bigint NOT NULL CONSTRAINT fk_HocPhiCanNop_student REFERENCES dbo.HoSoSV(ID),
    KeHoachID bigint NOT NULL CONSTRAINT fk_HocPhiCanNop_plan REFERENCES dbo.KeHoach(ID),
    MaHS nvarchar(128) NOT NULL,
    IDCode nvarchar(4) NOT NULL,
    Dot int NOT NULL,
    HienThi bit NULL,
    SoTien decimal(28,10) NULL,
    TepNguon nvarchar(128) NOT NULL,
    DuLieuGoc nvarchar(max) NULL,
    CONSTRAINT uq_HocPhiCanNop_import UNIQUE(MaHS,IDCode,Dot,IDGoc),
    CONSTRAINT ck_HocPhiCanNop_code CHECK(IDCode COLLATE Latin1_General_100_BIN2 LIKE '[0-9][0-9][12][01]'
        AND RIGHT(IDCode,2) IN ('10','20','21')),
    CONSTRAINT ck_HocPhiCanNop_raw CHECK(DuLieuGoc IS NULL OR ISJSON(DuLieuGoc)=1)
);
CREATE INDEX ix_HocPhiCanNop_student_plan ON dbo.HocPhiCanNop(HoSoSVID,KeHoachID);

IF (SELECT snapshot_isolation_state FROM sys.databases WHERE database_id=DB_ID()) <> 1
    OR CHANGE_TRACKING_CURRENT_VERSION() IS NULL
    THROW 51304, N'SIS SNAPSHOT/CT prerequisite missing for tuition exports.', 1;
ALTER TABLE dbo.HocPhiNop ENABLE CHANGE_TRACKING WITH (TRACK_COLUMNS_UPDATED=OFF);
ALTER TABLE dbo.HocPhiCanNop ENABLE CHANGE_TRACKING WITH (TRACK_COLUMNS_UPDATED=OFF);
