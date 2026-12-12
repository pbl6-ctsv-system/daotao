-- SYNC-08A. Nganh.NganhQGID is the only direct national-major reference.
-- Never derive it from the retired catalogue, including when it is NULL.
ALTER TABLE dbo.NganhTQ DISABLE CHANGE_TRACKING;

DROP TRIGGER dbo.tr_Nganh_same_major, dbo.tr_NganhTQ_same_major;
ALTER TABLE dbo.Nganh DROP CONSTRAINT fk_Nganh_NganhTQID;
ALTER TABLE dbo.NganhTQ DROP CONSTRAINT fk_NganhTQ_NganhQGID;
DROP INDEX ix_Nganh_NganhTQID ON dbo.Nganh;

ALTER TABLE dbo.Nganh DROP COLUMN NganhTQID;
-- The table owns its PK and the remaining code and national-major indexes.
DROP TABLE dbo.NganhTQ;
