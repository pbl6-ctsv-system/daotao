# DEV Đào tạo và đồng bộ sang CTSV

> **Cập nhật V10 (17/12/2026 — `feature/sync`):**
> - Migration `V10__nganh_khoa_ql_and_lophocphan.sql` bổ sung `dbo.Nganh.KhoaQLID` (`FK → DonVi.ID`) và bảng thứ 27 `dbo.LopHocPhan` (bật Change Tracking, chuẩn SHCN §3–§4). Provider đồng bộ xuất **27 tài nguyên** (`programs` có thêm `management_unit_source_id`; thêm `course-sections` tại `/api/dao-tao/lop-hoc-phan`).
> - Bộ seed mới 1 file duy nhất: `daotao/.local/seed_sis_dev_27_tables.sql` (`27` bảng / `452.247` dòng, nằm ngoài Git). Nạp bằng `.\dev.ps1 setup` rồi `.\dev.ps1 seed -ForceReplace` (sau khi dừng provider).

HP-SYNC-06/07 — 16/12/2026. Backend Đào tạo dùng sis_dev V9; CTSV dùng ctsv_dev V103. Học phí có hai bảng nguồn HocPhiNop/HocPhiCanNop, không có bảng tổng ở Đào tạo. CTSV tải đủ hai bảng rồi SUM/gộp kỳ khi đồng bộ. [Contract, bằng chứng và giới hạn](../../docs/shared/tuition-full-pair-sync.md).

**Quy tắc đã có: agent kiểm migration trên DB test; owner tự chạy migrate DEV.** Các lệnh migrate/setup dưới đây dành cho owner. daotao/dev.ps1 setup cũng chạy Flyway trên sis_dev; không được dùng nó như một lệnh build thuần. Lượt thực hiện16/12 agent đã migrate DEV không đúng quy tắc; hiện trạng và backup ghi trong bàn giao, không dùng lượt này làm tiền lệ cho phép tự migrate/repair/reset DEV.

## 1. Các file dữ liệu

- Seed nền riêng: daotao/.local/seed_sis_dev_24_tables.sql. Chỉ nạp khi dựng DB trống, không chạy lại trên DB đã có dữ liệu.
- Seed học phí riêng: daotao/.local/seed_sis_dev_tuition.sql và manifest cùng tên. Giữ đúng roster MaHS của seed nền; không thêm SV từ CSV ngoài roster.
- Cả hai file nằm ngoài Git. Không cần các script Python đã gỡ.
- Kỳ20/21 và raw NULL được giữ tại Đào tạo. CTSV mới gộp21→20, NULL/thiếu một phía=0, lưu mọi tổng âm/dương/0.
- Mốc kiểm dữ liệu hiện có:7.354 SV,22.439 dòng thực nộp,19.123 dòng phải nộp. Số tổng in sau seed là số dòng hiện có của26 bảng, không phải số dòng vừa thêm.

## 2. Kiểm trước rollout trên DB test

Các DB riêng sis_sync_test/ctsv_sync_test phải đúng DEV2022, owner, compat160, Vietnamese_100_CI_AS_SC và marker sync_test_owner=ctsv-sync-test-v1. Các test reset schema chỉ được dùng đúng DB test có guard; không trỏ về DEV. Cần DLL Windows Authentication và cổng SQL thực tế theo runbook môi trường.

- Đào tạo: SyncSourceSchemaAndBindingIT kiểm fresh/upgrade/SQL/schema/CT; CSV học vụ truyền qua -Ddaotao.hocvu.csv nếu khác đường dẫn mặc định.
- CTSV: SyncSchemaAndMigrationIT và SyncTwoBackendHttpIT kiểm migration/Hibernate và API hai backend thật, gồm full-pair/replay/rollback.
- Học bổng: HocPhiTachUpgradeSqlIT/HocPhiTachSqlIT/HoanTatLanXetSqlIT dùng DB HB có guard. Không xóa dữ liệu khi gặp NCTDT_OWNER_OPERATION_CLEANUP_REQUIRED. Bộ kiểm16/12 dùng opt-in DB NCTDT07 fresh hiện hành; DB HB cũ V89 được giữ nguyên.
- Đối chiếu source và script trước khi chạy; không bỏ assertion/guard hoặc repair checksum để làm test xanh.

## 3. Owner nâng schema DEV hiện có

Trước khi ghi, owner kiểm đúng instance/DB/marker, dữ liệu và Flyway prefix; sao lưu COPY_ONLY + CHECKSUM rồi RESTORE VERIFYONLY. SQL Express dùng backup không COMPRESSION.

CTSV phải có V99 thật từ remote, tiếp theo V100/V101 và hai bản vá giới hạn V102/V103. Không tái tạo V99 hoặc đổi số migration học phí. Các file đã áp phải giữ checksum; V100 chỉ được thêm GO trước lần áp thành công đầu tiên trong lượt kiểm này.

Owner chạy tại CTSV:

~~~powershell
Set-Location D:\ndatien\PBL6\ctsv
.\dev.ps1 stop
.\dev.ps1 migrate
~~~

Sau đó owner nâng Đào tạo (setup giữ dữ liệu, không tự chạy demo fixture):

~~~powershell
Set-Location D:\ndatien\PBL6\daotao
.\dev.ps1 stop
.\dev.ps1 setup
~~~

Setup kiểm checksum qua validateOnMigrate=true, áp phần pending rồi validate lại. Không standalone validate trước migrate để chặn nhầm V9 pending. Không reset checkpoint hoặc đổi source epoch.

Lưu ý build: helper chỉ dọn bản sao SQL trong target/classes/db/migration không còn ở source. Migration nguồn, log/test report và dữ liệu không bị xóa. Đây xử lý trường hợp đổi tên file để lại hai bản V99 trong build; không phải repair Flyway history.

## 4. Seed bổ sung học phí

Khi sis_dev đã có seed nền và V9, dừng provider rồi chạy đúng file bổ sung theo phạm vi đã được giao:

~~~powershell
Set-Location D:\ndatien\PBL6\daotao
.\dev.ps1 stop
.\dev.ps1 seed -SqlFile '.\.local\seed_sis_dev_tuition.sql'
.\dev.ps1 status
~~~

Không dùng -ForceReplace, không nạp lại seed nền. Patch có guard đích/V9, preflight FK/identity/conflict, transaction/XACT_ABORT và append theo khóa nhập. Bảng tạm dùng COLLATE DATABASE_DEFAULT; runner hỗ trợ file chỉ có một batch. Chạy lỗi phải rollback; không tự xóa một phần dữ liệu hoặc sửa history. Kiểm manifest SQL SHA256 sau khi nhận file riêng.

Bộ dữ liệu đã chạy16/12 có22.439 paid +19.123 due; HoSoSV vẫn7.354. Không coi mô tả append idempotent là bằng chứng đã chạy lặp seed trên DEV: lượt lặp seed chưa thực hiện.

## 5. Bật hai backend và đồng bộ qua CTSV

Sau khi owner nâng schema xong, chạy tại Đào tạo:

~~~powershell
.\dev.ps1 start
~~~

Chạy tại CTSV:

~~~powershell
.\dev.ps1 start -EnableSync
~~~

Mở https://127.0.0.1:5173, đăng nhập admin bằng cơ chế credentials của launcher, vào Đồng bộ dữ liệu:

1. Chọn Toàn bộ khi cần đồng bộ danh mục/SV trước; nhóm có26 mục dữ liệu (24 loại cũ và hai loại học phí).
2. Khi các parent đã sẵn sàng, có thể chọn riêng đủ Học phí thực nộp + Học phí phải nộp. Không chọn một phía.
3. Xem lại lý do, xác nhận và chờ SUCCESS. Dữ liệu học phí chỉ ghi sang CTSV qua luồng đồng bộ này.

Không dùng dev-sync.ps1 sync để kiểm toàn bộ học phí: lệnh demo đó chỉ xử lý units/ethnicities.

## 6. Kiểm sau đồng bộ — chỉ đọc

Tại CTSV:

~~~powershell
.\tools\dev\hocbong\Check-TuitionSync.ps1
~~~

Công cụ xác minh owner/marker của hai DB, tự tính tổng riêng hai nguồn và đối chiếu từng nhóm với CTSV, kiểm hai checkpoint cùng epoch/version. Không in mã SV/tên hoặc ghi dữ liệu.

Kết quả DEV16/12:11.121 nhóm; paid-only1.234; due-only186; due âm3 nhóm vẫn lưu; không thiếu parent/target và không lệch tiền. Readiness26/26, dirty/missing/error/running=0.25 bảng lịch sử HB giữ nguyên SHA256 qua nâng/sync. Cặp full-pair replay/no-op/rollback được kiểm trên DB test; không tiếp tục thao tác ghi DEV sau nhắc lại quy tắc owner.

HPKX Không xét theo học phí chưa triển khai. Không coi lưu được tiền âm/0 là đã nghiệm thu chạy xét toàn roster hoặc Excel cuối/Hội đồng/ký/công bố.

## 7. Dừng và xử lý lỗi

- Mỗi repo có launcher riêng: daotao/dev.ps1 stop dừng SIS; ctsv/dev.ps1 stop dừng CTSV.
- Pending migration/source changed: bàn giao owner phần migrate/setup; không tự gọi migrate DEV.
- BASELINE_CONFIRMATION_REQUIRED: dừng và đối chiếu dữ liệu legacy/manual, không tự nhận/xóa/gộp hoặc reset checkpoint.
- Migration checksum mismatch: so sánh file thật/history/backup; không tự repair.
- SQL seed lỗi: giữ thông báo lỗi và transaction rollback; không ForceReplace để né lỗi.
- Thiếu cấu hình nguồn SYNC: bật CTSV với -EnableSync sau khi schema đã được owner chuẩn bị.
