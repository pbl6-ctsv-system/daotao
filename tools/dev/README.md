# Hướng dẫn chạy Backend Đào tạo (`sis_dev`), nạp dữ liệu mẫu và đồng bộ sang CTSV

> Cập nhật source 16/12/2026: nguồn học phí dùng Đào tạo V9 và CTSV V100–101, 26 resource; các mốc V8/V98 bên dưới là quy trình nền trước task này. DB/seed/migration chưa được chạy trong lượt triển khai. [Contract và rollout hiện hành](../../docs/shared/tuition-full-pair-sync.md).
>
> Giữ seed nền 24 bảng. Bổ sung học phí bằng file riêng `.local/seed_sis_dev_tuition.sql` đã được tạo offline, không ForceReplace hoặc nạp lại seed nền vào DB đã có dữ liệu. File chỉ chứa MaHS thuộc seed nền; kỳ20/21 vẫn riêng ở Đào tạo. Hai script Python tạm tạo/test SQL đã được gỡ; chỉ dùng file SQL bổ sung đã chuẩn bị. CTSV tải đủ hai nguồn rồi SUM/gộp kỳ khi đồng bộ.

Tài liệu ngắn dùng chung cho cả nhóm (ĐRL, Học bổng, MGHP, SHCN).
Mỗi repo giữ đúng launcher của backend mình:
- **`daotao/dev.ps1`** → dựng, seed, bật/tắt **riêng Backend Đào tạo** (`sis_dev` V8 + HTTPS `:9443`).
- **`ctsv/dev.ps1`** → dựng, bật/tắt **riêng Backend + Frontend CTSV** (`ctsv_dev` V98 + `:8443` + `:5173`).

File dữ liệu **`seed_sis_dev_24_tables.sql`** (`24` bảng / `44.720` dòng) được gửi riêng ngoài Git để giữ repo nhẹ và sạch.

---

## 1. Chuẩn bị trước khi chạy

1. Hai repo `ctsv/` và `daotao/` nằm cạnh nhau trong cùng thư mục cha và đã `git pull` mới nhất.
2. SQL Server `DEV2022` đang chạy, máy đã có PowerShell 7 (`pwsh`) và JDBC DLL theo runbook DEV.
3. Tạo thư mục `daotao/.local/` (đã có sẵn trong `daotao/.gitignore`) và chép file **`seed_sis_dev_24_tables.sql`** vào:
   ```text
   daotao/.local/seed_sis_dev_24_tables.sql
   ```

> **Lưu ý:** `.\dev.ps1 seed` **chỉ nạp vào `sis_dev` (DB Đào tạo)**, tuyệt đối không ghi trực tiếp vào `ctsv_dev` hay DB test. Dữ liệu sang `ctsv_dev` đi qua nút đồng bộ thật trên web CTSV.

---

## 2. Quy trình 1 lần dựng & đồng bộ theo từng repo

### Bước 1 — Dựng nền CTSV *(chỉ làm 1 lần trên máy mới — chạy tại gốc `ctsv/`)*

```powershell
.\dev.ps1 setup
.\dev.ps1 certificate
# Thay <THUMBPRINT> bằng chuỗi Thumbprint vừa in ở trên:
.\dev.ps1 trust -ConfirmThumbprint '<THUMBPRINT>'
pwsh -NoProfile -File .\tools\dev\authz\Bootstrap-AuthzDev.ps1 -Action bootstrap
```

Chỉ bỏ qua Bước 1 khi build, schema và checksum đã khớp checkout, chứng thư hợp lệ và `dev.admin` có grant quản trị. Mốc kiểm SYNC-10 là V98. Với DB cũ, đối chiếu migration theo hướng dẫn CTSV và xin duyệt trước khi nâng. Nếu chỉ thay source, dừng đúng launcher CTSV và chạy `./dev.ps1 build` trong PowerShell.

### Bước 2 — Dựng `sis_dev`, nạp 24 bảng và bật Backend Đào tạo *(chạy tại gốc `daotao/`)*

```powershell
# 1) Dựng sis_dev V8 sạch (0 dòng) và ghép khóa TLS/service-key với ../ctsv
.\dev.ps1 setup

# 2) Nạp 24 bảng (44.720 dòng) từ daotao/.local/seed_sis_dev_24_tables.sql (~30–70 giây)
.\dev.ps1 seed
# (Hoặc trỏ đường dẫn bất kỳ: .\dev.ps1 seed -SqlFile 'D:\duong-dan\seed_sis_dev_24_tables.sql')

# 3) Bật riêng Backend Đào tạo (HTTPS :9443, mở đủ 24 tài nguyên)
.\dev.ps1 start

# (Tùy chọn) Kiểm tra trạng thái Provider và số dòng 24 bảng trong sis_dev:
.\dev.ps1 status
```

Kiểm nguồn gốc tệp SQL, đích `DEV2022 / sis_dev / V8`, guard và transaction trước khi chạy. Sau nạp, dùng `./dev.ps1 status` đối chiếu từng bảng với bộ dữ liệu đã duyệt. Riêng bộ mẫu này có 44.720 dòng trên 24 bảng. Dòng `SEED OK` chỉ phản ánh số đếm sau khi chạy. Nếu DB đã đủ dữ liệu thì bỏ qua seed.

### Bước 3 — Bật CTSV ở chế độ đồng bộ và bấm đồng bộ trên web *(chạy tại gốc `ctsv/`)*

```powershell
# Bật Backend CTSV (:8443) + Frontend (:5173) CÓ CỜ -EnableSync
.\dev.ps1 start -EnableSync

# Copy mật khẩu dev.admin vào clipboard
.\dev.ps1 credentials -Account admin
```

Trên trình duyệt:
1. Mở **`https://127.0.0.1:5173`** → đăng nhập **`dev.admin`** (dán mật khẩu, xong xóa clipboard bằng `Set-Clipboard -Value ''`).
2. Vào mục **`Đồng bộ dữ liệu`** (`/quan-tri/dong-bo`) → chọn **`Toàn bộ`** → bấm **`Xem lại và chạy`** → nhập **`Lý do đồng bộ`** (tối thiểu 5 ký tự) → bấm **`Xác nhận chạy`** → chờ trạng thái **`Thành công`** (`Sẵn sàng đọc: 24 / 24`).

### Bước 4 — Dừng từng bên độc lập khi xong việc

- Tại `daotao/`: `.\dev.ps1 stop` *(dừng riêng Backend Đào tạo — có thể tắt ngay sau khi đồng bộ xong cho nhẹ máy)*
- Tại `ctsv/`: `.\dev.ps1 stop` *(dừng riêng CTSV)*

> **Các ngày làm việc sau:** Chỉ cần đứng ở `ctsv/` chạy `.\dev.ps1 start` (không cần `-EnableSync` và không cần bật Đào tạo) để code/test nghiệp vụ ngay trên dữ liệu đã đồng bộ sẵn trong `ctsv_dev`.

---

## 3. Lỗi thường gặp & cách xử lý nhanh

| Tình huống | Cách xử lý |
|---|---|
| Web `/quan-tri/dong-bo` báo **"Nguồn Đào tạo • Chưa mở"** | Do bật CTSV bằng `.\dev.ps1 start` thiếu cờ `-EnableSync`. Tại `ctsv/`, chạy `.\dev.ps1 stop` rồi `.\dev.ps1 start -EnableSync`, sau đó bấm `F5` trên trình duyệt. |
| Báo **"sis_dev đã có dữ liệu"** *(muốn nạp đè lại từ đầu)* | Tại `daotao/`, dừng Đào tạo rồi nạp đè:<br>`.\dev.ps1 stop` rồi `.\dev.ps1 seed -ForceReplace` |
| Báo **"SIS Provider đang nghe trên cổng 9443"** | Tại `daotao/`, chạy `.\dev.ps1 stop` trước khi chạy `.\dev.ps1 seed`. |
| Báo **"Không tìm thấy file `seed_sis_dev_24_tables.sql`"** | Đặt file vào `daotao/.local/seed_sis_dev_24_tables.sql` hoặc truyền `-SqlFile '<đường-dẫn-file>'`. |
