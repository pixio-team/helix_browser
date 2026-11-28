# Helix Browser — Biên bản quyết định sản phẩm (bản 1.0)

Ngày: 2026-11-28. Ba vai: Product Owner (PO) đề xuất, CEO và CTO phản biện độc lập, sau đó
phản biện chéo một vòng. Tài liệu này ghi lại điều đã chốt và lý do, để lần sau không phải
tranh luận lại.

## 1. Dữ kiện đầu vào

**Đối thủ 1DM+** (xem trực tiếp trên Play Store ngày 2026-11-28): mua một lần ₫57.000,
4.8★ / 36K đánh giá, 100K+ lượt tải, 25 MB. Bản miễn phí 1DM có quảng cáo. Theo FAQ của
nhà phát triển: chặn quảng cáo bằng danh sách host/filter tự cập nhật, tắt chặn theo từng
trang, bắt link media, tải m3u8/MPD, torrent, tải nhiều phần, hẹn giờ. 1DM **không** hỗ trợ
tải YouTube vì vi phạm điều khoản YouTube. Điểm yếu do chính họ thừa nhận: khó dùng lúc đầu,
tải bị hệ thống giết khi chạy nền, bộ chặn làm hỏng một số trang.

**Hiện trạng Helix trước đợt này:**
- Chặn quảng cáo: khoảng 100 tên miền gõ cứng, so khớp chuỗi con đường dẫn trên mọi trang
  (chặn nhầm ví dụ `github.com/sponsors`), không có danh sách lọc, không cập nhật.
- Công tắc "Chặn quảng cáo" hiển thị BẬT nhưng mặc định trong code là TẮT.
- Subscription: Play Billing 6.1 (Play không còn nhận), một gói tháng, giá dự phòng gõ cứng
  "$2.99/month", Premium không mở khóa tính năng nào.
- Tải file: `DownloadManager` hệ thống, không gửi cookie, crash với `blob:`/`data:`.
- Không thể đưa lên Play: Play yêu cầu targetSdk 36 và Billing Library 8+ từ 2026-08-31.

## 2. Điểm tranh luận và kết quả

| Chủ đề | PO đề xuất | CEO | CTO | Chốt |
|---|---|---|---|---|
| Chặn quảng cáo miễn phí hay trả phí | Miễn phí bản cơ bản, trả phí để tự cập nhật | Phủ quyết: 100% miễn phí, kể cả cập nhật | Đồng ý CEO: danh sách cũ làm bản miễn phí trông như hỏng | **Miễn phí toàn bộ** |
| Bộ lọc | Engine cú pháp ABP đầy đủ | Đồng ý, cắt cú pháp thừa | Chỉ luật theo host + ngoại lệ, CSS chọn lọc; bỏ regex/scriptlet | **Engine theo host của CTO** |
| YouTube | Giữ script, bán trong Premium | Phủ quyết: không quảng bá, không thu tiền | Giữ ở mức "được thì tốt", miễn phí, không quảng bá | **Không nhắc tới ở đâu cả, không thu tiền** |
| Engine tải riêng | Đa luồng 16 phần, HLS, bắt media | Muốn "tải không chết" làm khẩu hiệu | Từ chối: 6–10 tuần, rủi ro đánh giá xấu | **Xem mục 3** |
| Gói Premium | Tháng + năm + trọn đời | Bỏ gói tháng; phải có trọn đời giá gần 1DM+ | Năm + trọn đời; không bán thứ chưa tồn tại | **Năm (dùng thử 7 ngày) + trọn đời** |
| Giá | $2.99/tháng, $14.99/năm, $24.99 trọn đời | $2.99/năm, $6.99 trọn đời, giá theo vùng hạ tương ứng | Không có ý kiến; giá đặt trên Play Console | **Theo CEO; giá luôn đọc từ Play** |
| Danh sách lọc đóng gói sẵn | Đóng gói EasyList | Chấp nhận nếu kiểm tra giấy phép | EasyList là GPL/CC BY-SA: chỉ đóng gói danh sách tự soạn, tải danh sách đầy đủ ở lần chạy đầu | **Seed tự soạn + tải ngay lần chạy đầu** |
| Xác thực giao dịch phía máy chủ | — | Hoãn được, nhưng phải sửa acknowledge | Hoãn: tính năng trả phí nằm ở máy khách | **Hoãn** |

## 3. Engine tải: cổng phát hành

CEO và CTO mâu thuẫn trực tiếp ở đây. Kết quả sau vòng phản biện chéo:

- CEO: "Thà phát hành không có engine tải riêng còn hơn có engine thiếu ổn định."
- CTO chấp nhận "engine lite" (một luồng, tạm dừng/tiếp tục bằng Range + If-Range) **chỉ khi**
  qua được bộ kiểm thử: MockWebServer (không hỗ trợ Range, validator đổi, mất kết nối giữa
  chừng, 416, đầy đĩa), kiểm thử giết tiến trình có checksum, và ma trận thiết bị thật
  (API 24/29/34/36, một máy Xiaomi hoặc Samsung, tắt màn hình 30 phút).
- Nếu chưa qua cổng: phát hành với `DownloadManager` hệ thống đã gia cố, và **không quảng bá
  tính năng tải** trên trang Store.

**Bản 1.0 đi theo nhánh dự phòng**: `DownloadManager` gia cố. Engine lite và tải nhiều phần
chuyển sang 1.1, cùng với việc thêm "tốc độ tải" vào Premium.

## 4. Phạm vi bản 1.0 (theo thứ tự làm)

1. Toolchain: targetSdk 36, Play Billing mới.
2. Sửa lỗi nền tảng (trang trắng do chặn main-frame, `pauseTimers()` làm đứng mọi tab, hộp
   thoại JS tự trả lời, liên kết `intent:`/`market:` chết, chèn HTML ở trang lỗi…).
3. Chặn quảng cáo v2: engine theo host, danh sách tự cập nhật, tắt theo từng trang, bộ đếm.
4. Billing viết lại + màn hình Premium đúng quy định công bố của Play.
5. Gia cố tải file.

**Premium ("Helix Plus") bán gì trong 1.0:** danh sách lọc tùy chỉnh, khóa ứng dụng bằng
sinh trắc học. Gói mỏng nhưng trung thực; không lấy lại bất cứ thứ gì đang miễn phí.

**Không làm trong 1.0:** torrent, tải YouTube, phát nền YouTube, ghép HLS, bắt link media,
tải nhiều phần, gói tháng, quảng cáo bên thứ ba trong bản miễn phí.

## 5. Quy tắc trang Store

- Được dùng: "Trình duyệt chặn quảng cáo với trình quản lý tải file".
- Cấm dùng: "tải mọi thứ", "Video/Movie Downloader", "tốt nhất", "#1", mọi nhắc đến YouTube.
- Màn hình Premium phải hiện giá, kỳ thanh toán, thời gian dùng thử và cách hủy ngay trên
  màn hình, có nút khôi phục giao dịch và liên kết quản lý gói.

## 6. Việc của chủ sản phẩm trên Play Console (code không làm thay được)

- Tạo subscription `helix_plus` với base plan `yearly` và offer dùng thử 7 ngày `trial7`.
- Tạo sản phẩm mua một lần `helix_plus_lifetime`.
- Đặt giá theo vùng; điền Data safety; đăng chính sách quyền riêng tư.
