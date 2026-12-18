# BIG CITY Backend

Java 21, Maven, máy chủ HTTP có sẵn của JDK. Thư viện ngoài duy nhất là SDK payOS (kèm Jackson).

```powershell
mvn -f backend/pom.xml package
java -jar backend/target/bigcity-server-1.0.0.jar          # cổng 8080
java -jar backend/target/bigcity-server-1.0.0.jar 9090     # cổng khác
```

Chạy trong IntelliJ: mở `backend/pom.xml` dạng dự án Maven, chạy lớp `vn.bigcity.BigCityServer` với thư mục làm việc là `backend` hoặc thư mục gốc dự án. Cấu hình xem [README gốc](../README.md#cấu-hình) và `bigcity.example.properties`.

## Mã nguồn

| Gói trong `src/main/java/vn/bigcity` | Phụ trách |
| --- | --- |
| `BigCityServer` | Khởi động, in trạng thái cấu hình, lịch đối soát payOS 10 giây/lần |
| `config/AppConfig` | Đọc biến môi trường và `bigcity.properties` |
| `auth/GoogleAuth` | OAuth Google: tạo URL, đổi code lấy id_token, kiểm tra |
| `auth/AccountService`, `auth/Role` | Mật khẩu PBKDF2, phiên, hồ sơ cá nhân, quyền, khoá, mật khẩu tạm, giới hạn đăng nhập sai |
| `resident/ResidentRequests` | Hồ sơ nhập vai, ticket hội thoại, đơn nạp, số dư, đối soát thủ công |
| `payment/PayOSPayments` | Tạo link, huỷ, đối soát, xác thực webhook payOS |
| `content/ContentStore` | `data/site.json`, `rules.json`, `news.json` (sửa bản tin có bản sao lưu) |
| `validation/Forms` | Kiểm tra độ dài, email, URL HTTPS, số |
| `storage/PropertiesStore` | Ghi tệp `.properties` nguyên tử |
| `http/*` | `BigCityHttpHandler` (tệp tĩnh, lỗi, header bảo mật), `Router`, `ApiSupport` (CSRF, phân quyền) và các nhóm API `PublicRoutes`, `AccountRoutes`, `ResidentRoutes`, `AdminRoutes` |

## API

Mọi đường dẫn `/api/admin/*` và `/api/staff/*` đi qua một lớp kiểm tra chung (ít nhất Hỗ trợ viên), sau đó từng API tự kiểm tra quyền cụ thể. Mọi yêu cầu `POST` từ trình duyệt dùng `application/x-www-form-urlencoded` và phải có header `Origin` trùng `BIGCITY_ORIGIN` (localhost và 127.0.0.1 được coi là một khi chạy cục bộ). Lỗi trả về `{"error": "..."}` với mã HTTP phù hợp.

| Phương thức | Đường dẫn | Quyền | Mô tả |
| --- | --- | --- | --- |
| GET | `/api/site`, `/api/news`, `/api/rules` | Công khai | Nội dung trang |
| GET | `/api/session` | Công khai | Tài khoản đang đăng nhập hoặc `{}`. Có `role` và `home` (`admin` cho nhân sự, `portal` cho cư dân) |
| POST | `/api/register` | Công khai | `username`, `password`, `email` (tuỳ chọn) |
| POST | `/api/login`, `/api/logout` | Công khai | Đăng nhập/đăng xuất, đặt cookie `bigcity_session` |
| GET | `/api/account` | Cư dân | Tổng quan: hồ sơ, số dư, trạng thái hồ sơ nhập vai, ticket mở |
| POST | `/api/account/profile` | Cư dân | `displayName`, `email`, `discord`, `gameId` |
| GET | `/api/auth/providers` | Công khai | `{"google": true/false}` |
| GET | `/api/auth/google/start?mode=login\|link` | Công khai / Cư dân | Chuyển sang Google |
| GET | `/api/auth/google/callback` | Google | Đăng nhập, tạo tài khoản hoặc liên kết; trả về `#/portal?google=<kết quả>` |
| POST | `/api/account/google/unlink` | Cư dân | Hủy liên kết (cần đã có mật khẩu) |
| POST | `/api/account/avatar` | Cư dân | Tải ảnh đại diện: body là byte ảnh JPG/PNG/WebP (≤ 400 KB). Giao diện tự cắt vuông 256×256 và nén trước khi gửi |
| POST | `/api/account/avatar/remove` | Cư dân | Xóa ảnh đại diện. Quản trị xóa ảnh người khác bằng `/api/admin/accounts` với `action=remove_avatar` |
| GET | `/api/avatar?u=<tên>&v=<phiên bản>` | Công khai | Ảnh đại diện (lưu ở `runtime/avatars/`; định dạng kiểm tra theo byte đầu tệp) |
| POST | `/api/account/password` | Cư dân | `current`, `password`. Đăng xuất các phiên khác |
| GET | `/api/resident/dashboard` | Cư dân | Dữ liệu trang Tổng quan: tài khoản, hồ sơ, ví + 3 giao dịch gần nhất, ticket, thông báo, 3 bản tin, link launcher/Discord/địa chỉ máy chủ |
| POST | `/api/resident/notifications/seen` | Cư dân | Đánh dấu đã xem thông báo (lưu `notificationsSeenAt` trong hồ sơ) |
| GET/POST | `/api/resident/application` | Cư dân | Xem/gửi hồ sơ: `title`, `body`, `characterAge`, `occupation`, `rules=yes` |
| GET/POST | `/api/resident/support` | Cư dân | Danh sách/mở ticket: `category`, `title`, `body` |
| POST | `/api/resident/support/reply` | Cư dân | `id`, `message`, `action=reply|close` |
| GET/POST | `/api/resident/deposits` | Cư dân | Ví và lịch sử; tạo đơn `amount`. `?sync=payos-…` đối soát ngay |
| POST | `/api/resident/deposits/cancel` | Cư dân | `id` |
| GET | `/api/admin/stats` | Hỗ trợ viên | Người chơi, hồ sơ chờ duyệt, giao dịch, ticket chờ phản hồi, 5 việc mới nhất |
| GET/POST | `/api/admin/config` | Quản trị | Trạng thái máy chủ (chỉ đọc) và sửa `data/site.json` |
| GET | `/api/staff/requests` | Hỗ trợ viên | Lọc `kind`, `status`, `q` |
| POST | `/api/staff/requests` | Hỗ trợ viên / Quản trị | Duyệt hồ sơ, trả lời ticket (`message`, `action`); giao dịch cần Quản trị. Luôn gửi `id` và `revision` |
| POST | `/api/staff/sync` | Quản trị | Đối soát ngay một đơn payOS |
| GET/POST | `/api/admin/accounts` | Hỗ trợ viên xem / Quản trị sửa | `action=role|lock|unlock|reset` |
| POST | `/api/admin/news` | Quản trị | `action=save|delete` |
| POST | `/api/payos/webhook` | payOS | Xác thực chữ ký checksum |
| GET | `/api/game/player` | FiveM | `Authorization: Bearer <BIGCITY_GAME_TOKEN>`, `?identifier=` hoặc `?username=` |

## Đăng nhập Google

1. Vào [Google Cloud Console](https://console.cloud.google.com/) → tạo dự án (ví dụ `BIG CITY Web`).
2. **APIs & Services → OAuth consent screen**: chọn **External**, điền tên ứng dụng `BIG CITY`, email hỗ trợ, logo nếu có. Scope chỉ cần `openid`, `email`, `profile` (mặc định). Bấm **Publish app** để ai cũng đăng nhập được (khi còn ở chế độ Testing chỉ các email được thêm vào Test users mới dùng được).
3. **APIs & Services → Credentials → Create credentials → OAuth client ID**, loại **Web application**.
   - **Authorized JavaScript origins**: `https://<tên-miền>` (và `http://127.0.0.1:8080` khi chạy trên máy).
   - **Authorized redirect URIs**: `https://<tên-miền>/api/auth/google/callback` (và `http://127.0.0.1:8080/api/auth/google/callback`). Phải trùng chính xác với `BIGCITY_ORIGIN` + `/api/auth/google/callback`.
4. Chép **Client ID** và **Client secret** vào `GOOGLE_CLIENT_ID`, `GOOGLE_CLIENT_SECRET` trong `bigcity.properties`, khởi động lại Java. Cửa sổ Java in ra `Google: đã bật, Redirect URI: …`, đối chiếu với Google Cloud.

Hoạt động:

- Màn hình đăng nhập có nút **ĐĂNG NHẬP BẰNG GOOGLE** (chỉ hiện khi đã cấu hình).
- Google chưa gắn tài khoản nào → tạo tài khoản mới: tên tài khoản lấy từ phần trước `@` của email (thêm `_2`, `_3` nếu trùng), tên hiển thị và email lấy từ Google. Tài khoản này chưa có mật khẩu; người chơi đặt mật khẩu trong **Cá nhân** nếu muốn đăng nhập bằng tên tài khoản.
- Tài khoản có sẵn: đăng nhập bằng mật khẩu rồi bấm **LIÊN KẾT GOOGLE** trong **Cá nhân** (admin: **Cấu hình**). Web không tự gộp theo email để tránh chiếm tài khoản.
- Một tài khoản Google chỉ gắn với một tài khoản BIG CITY. Tài khoản bị khóa không đăng nhập Google được. Email Google chưa xác minh bị từ chối.
- Bảo mật: OAuth 2.0 Authorization Code + PKCE, `state` dùng một lần và gắn với cookie trình duyệt (chống đăng nhập giả mạo), `id_token` lấy trực tiếp từ máy chủ Google và kiểm tra `iss`, `aud`, `exp`. Liên kết lưu trong `runtime/google/` và hồ sơ tài khoản; sao lưu cùng `runtime/`.
- Khi sửa giao diện bằng `npm run dev` (cổng 5173), sau khi Google trả về, trình duyệt sẽ ở địa chỉ Java (`BIGCITY_ORIGIN`). Phiên đăng nhập vẫn dùng chung vì cookie không phân biệt cổng.

## Nạp tiền qua payOS

1. Trong my.payos.vn tạo kênh thanh toán, lấy **Client ID**, **API Key**, **Checksum Key** và đặt vào `PAYOS_CLIENT_ID`, `PAYOS_API_KEY`, `PAYOS_CHECKSUM_KEY`. Đặt `BIGCITY_ORIGIN` là địa chỉ HTTPS thật để người chơi được đưa về đúng trang sau khi trả tiền.
2. Đặt Webhook URL của kênh là `https://<tên-miền>/api/payos/webhook`. Webhook chỉ để báo sớm; Java luôn hỏi lại API payOS theo mã đơn trước khi cộng tiền, và vẫn tự đối soát 10 giây/lần nếu không có webhook.
3. Người chơi nạp 10.000–10.000.000 VNĐ, mỗi tài khoản một đơn chờ. Link hết hạn sau 30 phút.

Xử lý lỗi:

| Tình huống | Kết quả |
| --- | --- |
| payOS từ chối tạo link (sai khoá, dữ liệu không hợp lệ) | Đơn chuyển **Không thành công** kèm mã lỗi, người chơi tạo đơn mới ngay |
| Mất kết nối payOS | Đơn giữ **Chờ thanh toán** với thông báo “Đang kết nối lại”, Java thử lại. Người chơi có thể huỷ |
| Người chơi huỷ khi chưa có link | Java kiểm tra payOS; nếu chưa tồn tại thì huỷ ngay, nếu đã có thì huỷ trên payOS |
| Trả thiếu/thừa hoặc trả sau khi link hết hạn | **Cần đối soát**. Quản trị kiểm tra trên payOS rồi vào Quản trị → Giao dịch → Xử lý để cộng số tiền thực nhận hoặc từ chối |
| Không liên lạc payOS suốt 1 ngày sau hạn và chưa từng có link | Đơn hết hạn |

`PAYOS_BASE_URL` chỉ dùng khi kiểm thử với máy chủ giả lập; để trống trên máy thật.

Số dư hiện chỉ dùng trên web (tổng các đơn đã cộng). Chưa có chức năng tiêu số dư hay chuyển vào game.

## Kết nối máy chủ FiveM

Đặt `BIGCITY_GAME_TOKEN` thành một chuỗi ngẫu nhiên dài và dùng cùng giá trị trong resource FiveM. Người chơi điền **Mã định danh FiveM** (ví dụ `license:…`) trong Trang cá nhân. Máy chủ game gọi:

```
GET https://<tên-miền>/api/game/player?identifier=license:xxxx
Authorization: Bearer <BIGCITY_GAME_TOKEN>
```

Kết quả: `found`, `username`, `role`, `locked`, `whitelisted` (hồ sơ đã duyệt), `allowed` (đã duyệt và không bị khoá), `characterName`, `balance`. Ví dụ chặn người chưa được duyệt trong `server.lua`:

```lua
local API = GetConvar('bigcity_api', 'https://bigcity.vn')
local TOKEN = GetConvar('bigcity_token', '')

AddEventHandler('playerConnecting', function(name, setKickReason, deferrals)
  local src = source
  deferrals.defer()
  local license = GetPlayerIdentifierByType(src, 'license')
  PerformHttpRequest(API .. '/api/game/player?identifier=' .. license, function(status, body)
    local data = status == 200 and json.decode(body) or nil
    if data and data.allowed then deferrals.done()
    else deferrals.done('Bạn chưa được duyệt hồ sơ tại ' .. API) end
  end, 'GET', '', { Authorization = 'Bearer ' .. TOKEN })
end)
```

Đoạn Lua là mẫu, cần thử trên máy chủ FiveM của BIG CITY. Cần cung cấp: địa chỉ HTTPS của web mà máy chủ game truy cập được, giá trị `BIGCITY_GAME_TOKEN`, và loại mã định danh muốn dùng (license, steam hoặc discord).

## Vận hành

- Sao lưu `runtime/` (accounts, profiles, requests, sessions.properties) và `data/`.
- Nhật ký thao tác quản trị (`[admin] …`) và lỗi (`[error] …`, `payOS …`) in ra cửa sổ Java.
- Luật trong `data/rules.json` là mẫu; chỉnh trước khi mở cửa. Liên kết Discord, TikTok, YouTube, launcher, trailer, địa chỉ máy chủ FiveM (`serverAddress`, ví dụ `cfx.re/join/abc123`) và danh sách thành viên nằm trong `data/site.json`; sửa được tại Khu điều hành → Cấu hình. Cư dân đã được duyệt thấy lệnh `connect` và nút mở FiveM khi có `serverAddress`.
- Ngày tham gia lưu trong `runtime/profiles/<tên>.properties` (`createdAt`). Tài khoản cũ chưa có hồ sơ được gán một lần theo thời điểm tệp mật khẩu rồi giữ cố định.
