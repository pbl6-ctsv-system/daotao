-- DAOTAO-M1 (SYNC-02): source schema alignment (G1 nullable FKs, PhanCongLop, HoSoCanBo.MaHS NOT NULL + UNIQUE).
SET NOCOUNT ON;
SET XACT_ABORT ON;

-- 1. G1: Align 2 optional course-equivalence/replacement FK columns to NULL (preserving indexes and FKs).
IF EXISTS (SELECT 1 FROM sys.indexes WHERE object_id = OBJECT_ID(N'dbo.KhungCT') AND name = N'ix_KhungCT_HocPhanDuocThayTheID')
    DROP INDEX [ix_KhungCT_HocPhanDuocThayTheID] ON [dbo].[KhungCT];
ALTER TABLE [dbo].[KhungCT] ALTER COLUMN [HocPhanDuocThayTheID] bigint NULL;
CREATE NONCLUSTERED INDEX [ix_KhungCT_HocPhanDuocThayTheID] ON [dbo].[KhungCT] ([HocPhanDuocThayTheID]);

IF EXISTS (SELECT 1 FROM sys.indexes WHERE object_id = OBJECT_ID(N'dbo.DiemKyHoc') AND name = N'ix_DiemKyHoc_HocPhanTuongDuongID')
    DROP INDEX [ix_DiemKyHoc_HocPhanTuongDuongID] ON [dbo].[DiemKyHoc];
ALTER TABLE [dbo].[DiemKyHoc] ALTER COLUMN [HocPhanTuongDuongID] bigint NULL;
CREATE NONCLUSTERED INDEX [ix_DiemKyHoc_HocPhanTuongDuongID] ON [dbo].[DiemKyHoc] ([HocPhanTuongDuongID]);

-- Retire both tracked resources before removing their source tables.
IF EXISTS (SELECT 1 FROM sys.change_tracking_tables WHERE object_id = OBJECT_ID(N'dbo.DiemMien'))
    ALTER TABLE dbo.DiemMien DISABLE CHANGE_TRACKING;
IF EXISTS (SELECT 1 FROM sys.change_tracking_tables WHERE object_id = OBJECT_ID(N'dbo.TienDoSinhVien'))
    ALTER TABLE dbo.TienDoSinhVien DISABLE CHANGE_TRACKING;
DROP TABLE dbo.DiemMien, dbo.TienDoSinhVien;

-- 2. G2: a position belongs to a student, class and plan.
CREATE TABLE dbo.PhanCongLop (
    ID bigint IDENTITY(1,1) NOT NULL CONSTRAINT pk_PhanCongLop PRIMARY KEY,
    LopID bigint NOT NULL CONSTRAINT fk_PhanCongLop_Lop REFERENCES dbo.Lop(ID),
    KeHoachID bigint NOT NULL CONSTRAINT fk_PhanCongLop_KeHoach REFERENCES dbo.KeHoach(ID),
    HoSoSVID bigint NOT NULL CONSTRAINT fk_PhanCongLop_HoSoSV REFERENCES dbo.HoSoSV(ID),
    MaChucVu nvarchar(64) NOT NULL,
    NgayGan datetimeoffset(7) NULL,
    NguoiGan nvarchar(512) NULL,
    CONSTRAINT ck_PhanCongLop_MaChucVu CHECK (LEN(TRIM(NCHAR(9)+NCHAR(10)+NCHAR(11)+NCHAR(12)+NCHAR(13)+N' ' FROM MaChucVu)) > 0),
    CONSTRAINT uq_PhanCongLop_assignment UNIQUE (LopID, KeHoachID, HoSoSVID, MaChucVu)
);

-- 3. G3: Enforce non-null, non-blank, unique staff code on HoSoCanBo (fail fast; never fabricate codes).
IF EXISTS (SELECT 1 FROM [dbo].[HoSoCanBo] WHERE [MaHS] IS NULL OR LTRIM(RTRIM([MaHS])) = N'')
    THROW 51301, N'HoSoCanBo.MaHS contains NULL or blank values; resolve source data before enforcing NOT NULL/UNIQUE.', 1;

IF EXISTS (SELECT 1 FROM [dbo].[HoSoCanBo] GROUP BY [MaHS] HAVING COUNT(*) > 1)
    THROW 51302, N'HoSoCanBo.MaHS contains duplicate values; resolve source data before enforcing UNIQUE.', 1;

IF EXISTS (
    SELECT 1 FROM sys.columns
    WHERE object_id = OBJECT_ID(N'dbo.HoSoCanBo') AND name = N'MaHS' AND is_nullable = 1)
    ALTER TABLE [dbo].[HoSoCanBo] ALTER COLUMN [MaHS] nvarchar(128) NOT NULL;

IF NOT EXISTS (
    SELECT 1 FROM sys.key_constraints
    WHERE type = 'UQ' AND parent_object_id = OBJECT_ID(N'dbo.HoSoCanBo') AND name = N'uq_HoSoCanBo_MaHS')
    ALTER TABLE [dbo].[HoSoCanBo] ADD CONSTRAINT [uq_HoSoCanBo_MaHS] UNIQUE ([MaHS]);

IF NOT EXISTS (
    SELECT 1 FROM sys.check_constraints
    WHERE parent_object_id = OBJECT_ID(N'dbo.HoSoCanBo') AND name = N'ck_HoSoCanBo_MaHS_nonblank')
    ALTER TABLE [dbo].[HoSoCanBo] ADD CONSTRAINT [ck_HoSoCanBo_MaHS_nonblank] CHECK (LTRIM(RTRIM([MaHS])) <> N'');
