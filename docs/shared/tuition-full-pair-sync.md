# Đồng bộ học phí toàn bộ từ Đào tạo — 16/12/2026

Trạng thái: đã triển khai source; chưa áp migration/seed, chưa kiểm SQL Server hoặc hai backend thật. Owner đã chốt tổng hợp tại CTSV ngay khi đồng bộ. Không thêm bảng tổng hợp tại Đào tạo.

## Contract nguồn và mapping

| Resource / GET (CT-26) | Bảng dòng Đào tạo | Trường tiền | Đích tổng CTSV |
|---|---|---|---|
| tuition-paid-lines / `/api/dao-tao/hoc-phi-nop` | HocPhiNop | HocPhiNop → paid_amount nullable | hoc_phi_sinh_vien_ky.hoc_phi_da_nop |
| tuition-due-lines / `/api/dao-tao/hoc-phi-can-nop` | HocPhiCanNop | SoTien → due_amount nullable | hoc_phi_sinh_vien_ky.hoc_phi |

Mỗi dòng có source_id, student_source_id, student_record_code, plan_source_id, semester_code và một trường tiền. source_id nằm ở envelope item; các trường còn lại ở data. ID/reference/version/decimal dùng chuỗi theo schema, không Number/float. Decimal nguồn và tổng lưu là decimal(28,10), không tự làm tròn. Due âm ở dòng raw vẫn được truyền nguyên để cộng các điều chỉnh đúng.

Đào tạo giữ mã kỳ raw `xx20` và `xx21`, FK tới đúng KeHoach raw. CTSV kiểm FK/code rồi chuẩn hóa `xx21→xx20` cùng năm; `xx10` không đổi. Hai tập được SUM riêng theo student_source_id+kỳ chuẩn rồi ghép union. Không JOIN các dòng nhiều-nhiều, SUM DISTINCT, chọn latest, hoặc lọc Dot/HienThi. Các ID local, source PK và MaHS có miền riêng.

NULL ở từng dòng của cả paid_amount và due_amount đều được tính bằng 0; thiếu toàn bộ một phía cũng dùng 0. Tổng âm/dương/0 của cả hai khoản đều được đồng bộ và lưu nguyên giá trị. Không bỏ nhóm, ABS/clamp hoặc đổi số âm thành 0. Báo cáo chỉ ghi nhận các nhóm có tổng due âm đã lưu. Chính sách này thuộc tầng SYNC/Foundation; điều kiện Không xét do học phí NULL hoặc <=0 của HB là task HPKX đang PLANNED, chưa được triển khai bởi sửa đổi này. Tiền học bổng/Hội đồng vẫn theo miền nghiệp vụ riêng hiện hành.

## Đơn vị đồng bộ và transaction

Hai resource là `kind=TUITION_INPUT`, cùng target tổng, không phải hai mapper trực tiếp. Registry giữ kiểm unique target cho 24 resource trực tiếp; JdbcFoundationTarget từ chối input học phí. ALL gồm 26 resource. CUSTOM phải chọn đủ cặp; standalone chọn một tên trong cặp sẽ chạy cả cặp, không công bố riêng một cột. Retry bao gồm cả cặp khi một phía cần phục hồi. DAG phụ thuộc plans/students và các ancestor của chúng; quyền quản trị SYNC, service key và allowlist hiện hành giữ nguyên.

Mỗi lượt luôn yêu cầu full export cả hai nguồn, kể cả khi đã có checkpoint. HTTP ở ngoài SQL transaction. CTSV dùng map tổng hợp có giới hạn bởi 250.000 dòng/128MiB/120 giây mỗi export, trang tối đa 500; không lưu mirror chi tiết lâu dài. Metadata mỗi trang, thứ tự source_id, cursor, mode, giới hạn, schema phải đúng. Tổng được tính lại từ đầu mỗi lượt, không cộng vào số đã lưu.

Chỉ ghép export cùng source_epoch và to_version. Khác upper/epoch hoặc export hết hạn thì bỏ cả cặp và thử lại, tối đa 3 cặp; hết lượt giữ nguyên bộ tiền cũ. Đây là kiểm bảo thủ trên CT version toàn DB; cần kiểm vận hành khi nguồn có nhiều ghi đồng thời. Chưa triển khai endpoint snapshot chung cho hai tập và chưa nới kiểm này.

Cả hai resource lock/generation/owner trên cùng một dedicated SQL session, tham gia group/read gate/fence hiện có. Một transaction cuối kiểm cha và ownership, resolve identity, upsert đúng tổng, reconcile absent, ghi hai checkpoint, hai run SUCCESS, báo cáo và audit. Group items cũng thành SUCCESS trong transaction đó. Completion giải phóng export sau kết quả commit; lỗi cleanup không ghi lại tiền. Unknown commit ACK đọc lại cả hai run để xác định đã commit, không áp thêm số tiền.

Aggregate identity là `tuition:<student_source_id>:<kỳ chuẩn>` trong miền hệ nguồn; không giả source_id của dòng raw. Mapping `tuition-full-sum-21-to-20-1`. Target PK local ổn định; hash chỉ căn cứ identity/code/tổng/mapping, không export ID. Replay không đổi tiền/presence là no-op, giữ timestamp, hash và lineage lần ghi trước. Target giữ FK hai run lần thay đổi thực. Run/audit luôn có hai export/checkpoint nguồn của lần kiểm mới.

Không tự nhận hàng manual/legacy/khác hệ nguồn cùng SV+kỳ, hoặc tự gộp hàng raw kỳ21 đã có trong CTSV; chặn `BASELINE_CONFIRMATION_REQUIRED` để đối chiếu và quyết định riêng. Không dùng xác nhận baseline của units để cấp quyền nhận học phí legacy. Xóa dòng nguồn/chuyển kỳ/chuyển SV được phản ánh bằng full refresh, chuyển hàng tổng cũ thành absent, không DELETE vật lý.

## Báo cáo và tương thích Học bổng

Lịch sử quản trị SYNC `/luot` thêm field nullable `reconciliation`. Run cũ và resource khác trả null. Báo cáo có mappingVersion, paidRunId, dueRunId, paidRows, dueRows, totalGroups, publishedGroups, paidOnlyGroups, dueOnlyGroups, negativeDueGroupCount, missingSidePolicy=ZERO, nullAmountPolicy=ZERO, negativeDuePolicy=KEEP_SIGNED. negativeDueGroups chứa source student ID/kỳ chuẩn/tổng due âm đã lưu, tối đa 100 chi tiết, cờ negativeDueDetailsTruncated. publishedGroups bằng totalGroups: không có nhóm bị bỏ qua vì số tiền âm. Không đưa MaHS/họ tên vào báo cáo.

Lượt xét mới dùng `KKHT-GROUPS-FULL-3`, result format4, used-values3, run-source pages3, output digest3. Công thức vẫn due×A/B/C và HALF_UP cuối; quỹ vẫn 8% paid toàn nhóm, kể cả paid âm. Fund basis mới format2. FULL-1/result2 và FULL-2/result3 giữ cách đọc, hash và guard cũ; FULL-2 vẫn dùng page2 và due. Không UPDATE snapshot/result/export/receipt/Council/review lịch sử. JSON public result.tuition vẫn là paid; amountBasis.tuition là due cho phiên mới. UI chấp nhận fund basis1/2, basis1 vẫn không nhận tổng paid âm.

## Schema và rollout chưa thực hiện

Đào tạo V9 tạo đúng HocPhiNop/HocPhiCanNop và bật CT. Nop giữ ID CSV duy nhất; CanNop dùng identity nội bộ, IDGoc và UQ raw(MaHS,IDCode,Dot,IDGoc), không gộp kỳ trong khóa import. DuLieuGoc giữ provenance JSON; CanNop có TepNguon. Không có bảng projection tổng nguồn.

CTSV V100 thêm lineage/báo cáo và cho phép signed due/paid ở mapping mới. V101 mở result4/fund basis2 cùng các guard/trigger phiên mới; không sửa migration cũ hoặc backfill. Giữ append-only, ETag/CAS/receipt, lease/generation, exact source/fund hash và FK/UQ. Các migration mới mới được kiểm tĩnh, SQL runtime NOT VERIFIED.

SQL bổ sung đã được chuẩn bị offline từ CSV và roster seed thực tế; chỉ giữ MaHS có trong seed nền, thêm metadata kỳ raw2521 từ KeHoach.csv khi cần, giữ raw NULL/kỳ và khóa import. Output riêng `.local/seed_sis_dev_tuition.sql` + manifest; không ghi đè seed nền hoặc chứa CSV vào Git. Hai công cụ Python tạo/test SQL đã được gỡ theo yêu cầu thu gọn; không có dependency Python để chạy SQL hoặc ứng dụng. Patch kiểm sis_dev/DEV2022/owner marker/V9, preflight FK/identity/conflict, append idempotent trong một transaction. Chưa chạy patch này trên DB.

Thứ tự vận hành sau khi được giao quyền DB: kiểm/bảo toàn hiện trạng → kiểm fresh và upgrade Đào tạo V9, CTSV V100–101 → patch seed append → provider mở đủ cặp → SYNC full pair → đối chiếu số nhóm/tiền âm và dương → quỹ/worker/kết quả và bảo toàn lịch sử. DB hiện hành và JAR/DEV chưa được xác minh trong lượt này. Không chạy launcher tự migrate hoặc reset checkpoint để ép full.

Version CTSV V99 được owner thông báo đã có trên remote. Hai migration học phí chưa áp đã chuyển thành V100/V101. Checkout hiện chưa nhận V99; không fetch/merge hoặc dựng lại V99 trong task này. Phải đối chiếu V99 thật trước kiểm upgrade/rollout; chưa kết luận compatibility SQL với file chưa có local.
