# 轻页 LanPage 0.0.1

轻页 LanPage là máy chủ website tĩnh trong mạng LAN kèm trang quản trị web: biến điện thoại Android, PC Windows hoặc thiết bị Linux thành một máy chủ nhỏ truy cập được từ mọi thiết bị cùng Wi‑Fi.

## Tính năng

- Lưu trữ nhiều site: mỗi site ở `http://ip-thiết-bị:cổng/tên-site/`, có trang chủ, danh sách thư mục, chia sẻ tệp đơn lẻ, tên miền tùy chỉnh và gắn IP nội bộ.
- Trang quản trị web: `/admin/` quản lý site, kiểm soát truy cập, khách truy cập, nhật ký kiểm toán, yêu cầu trực tiếp, công cụ mạng, HTTPS, NAS và triển khai một chạm.
- Trình xem trực tuyến: xem trước ảnh, âm thanh/video, PDF, văn bản, Markdown; duyệt ZIP chỉ đọc và kiểm tra hash tệp.
- NAS nội bộ: duyệt, tải lên, tải xuống và tạo thư mục trong `/nas/`; chỉ cho phép LAN và loopback.
- Công cụ mạng: đo tốc độ, kiểm tra IP/cổng, Ping chủ động, giám sát Ping vào, ước lượng khoảng cách LAN và tường lửa tầng ứng dụng.
- 22 ngôn ngữ: giao diện tích hợp 22 ngôn ngữ; Android giữ nguyên View gốc của Android (không dùng giao diện Miuix/Compose).

## Cấu trúc dự án

```text
LanPageNative/   Android + shared server core + web admin assets
LanPageWinJvm/   Windows / Linux desktop (JVM + Swing native UI)
docs/i18n/       README translations (22 languages)
VERSION          0.0.1
```

## Biên dịch

```bash
cd LanPageWinJvm && bash build.sh
cd LanPageNative && bash scripts/build-android.sh
```

## Phiên bản

Phiên bản thống nhất hiện tại: **0.0.1** (Android `versionName=0.0.1` / `versionCode=1`; desktop `KERNEL_VERSION` / `APP_VERSION`; quản trị web `v0.0.1`).

## License

[MIT](../../LICENSE)

## Thông báo an toàn & miễn trừ trách nhiệm

Dự án được cung cấp "NGUYÊN TRẠNG", không kèm bất kỳ bảo đảm rõ ràng hay ngụ ý nào. Chỉ sử dụng trên mạng và thiết bị mà bạn được phép hợp pháp; không dùng để truy cập trái phép, tấn công hoặc xâm phạm quyền của người khác. Người dùng tự chịu mọi rủi ro và hậu quả; trong phạm vi pháp luật cho phép, nhà phát triển và người đóng góp không chịu trách nhiệm. Xem DISCLAIMER.md và SECURITY.md để biết đầy đủ điều khoản.

[完整条款 / Full disclaimer](../../DISCLAIMER.md) · [安全策略 / Security policy](../../SECURITY.md)
