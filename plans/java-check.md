# Kiểm tra Java khi lưu file

Mở rộng check `syntax` đang có: ngoài cú pháp, báo cả import không có thật, sai kiểu, sai tên. Thư viện thiếu thì tải bằng Maven.

## 1. Hiện trạng

- `Syntax.check` chỉ gọi `task.parse()`, nên chỉ thấy lỗi cú pháp. Import sai không bị báo.
- `Sources.java` đã biết lấy classpath từ Maven, lưu lại, và hỏi lại khi `pom.xml` đổi. Hiện chỉ Cmd+click dùng.
- Lần hỏi Maven thứ hai có chạy `compile`: hỏng khi code đang viết dở, đúng lúc cần check.
- `Launch.launcher` tìm được Maven do `aio-plugins-java-maven` tải, nhưng bỏ qua bản Maven và profile mà người dùng chọn trong tab Maven.
- App đã hỗ trợ check khi lưu (`⚙`), tối đa 2 phút mỗi lần. Không cần sửa `work-noti`.

Đã đo trên một project thật (Java 21, 676 file, có Lombok 1.18.36), 40 file ngẫu nhiên:

| Cách làm | File bị báo nhầm | Thời gian |
| --- | --- | --- |
| Không chạy Lombok | 12 / 40 | 0,1 giây mỗi file |
| Lombok trên JDK 25, là bản plugin đang tự chọn | 40 / 40 (Lombok bị crash) | |
| Lombok trên JDK 21, dùng `target/classes` | 0 / 40 | 0,2 giây mỗi file |
| Lombok trên JDK 21, đọc toàn bộ mã nguồn | 0 | 4,1 giây cho cả project |

Thời gian chưa tính lúc khởi động plugin.

## 2. Kết quả cuối cùng

- Lưu file `.java` thì các lỗi sau được gạch chân: cú pháp, import class hoặc package không có thật, sai tên, sai kiểu.
- Chạy hai bước: kiểm tra nhanh với `target/classes`; có lỗi thì kiểm tra lại với toàn bộ mã nguồn, và chỉ báo lỗi còn lại. Nhờ vậy `target` cũ không gây báo nhầm.
- Chạy bằng JDK gần nhất với phiên bản của project (từ 17 trở lên), để Lombok cũ không bị crash. Nếu vẫn crash thì chỉ báo lỗi cú pháp và import.
- Thư viện khai báo trong `pom.xml` mà máy chưa có thì Maven tự tải, dùng đúng bản Maven và profile đã chọn trong tab Maven.
- Thư viện **không** có trong `pom.xml` thì báo lỗi ở dòng import. Plugin không đoán và không tự sửa `pom.xml`.
- Maven và Lombok chạy code của project, nên chỉ dùng sau khi bấm *Allow* hoặc đã Run một lần. Chưa cho phép thì vẫn chỉ kiểm tra cú pháp như hiện nay, kèm một gợi ý.
- Code chính không thấy thư viện scope `test`; code test thì thấy đủ.
- Tải hỏng thì lần lưu sau chỉ thử offline; 10 phút sau, hoặc khi `pom.xml` đổi, mới lên mạng lại.
- Không lấy được danh sách thư viện (mất mạng, Maven lỗi) thì chỉ kiểm tra cú pháp và nói rõ lý do, không báo hàng loạt import sai.

## 3. File cần sửa

- `src/Syntax.java`: thêm phân tích đầy đủ, hai bước, và cách xử lý khi Lombok crash.
- `src/Sources.java`: cho `Syntax` dùng chung phần lấy thư viện; thêm bước tải không cần `compile`; hỏi lại khi file `.jar` đã lưu không còn.
- `src/Launch.java`: đọc bản Maven và profile đã chọn trong `aio-maven/projects`.
- `src/Main.java`: truyền `settings` vào check, và chạy lại bằng JDK phù hợp khi cần.
- `plugin.json`: đổi tên check thành *Java*, thêm nhóm `severity` cho gợi ý.
- `panel/index.html`: câu giải thích của *Allow* nói thêm về check.
- `README.md`: mục *In the editor* và bảng lỗi.
- `tests/check.sh` (mới): project mẫu nhỏ, chạy check và so kết quả.

## 4. Việc cần làm

- [x] Test trước
  - [x] Mẫu: đúng hết, sai cú pháp, import sai của JDK, của project, của thư viện, sai kiểu, có Lombok
  - [x] Mẫu: chưa *Allow*, thư viện chưa có trong `~/.m2` (dùng kho tạm), code đang viết dở
- [x] Thư viện
  - [x] Tách phần lấy classpath để dùng chung
  - [x] Tải không cần `compile`, theo lựa chọn trong tab Maven
- [x] Kiểm tra
  - [x] Phân tích hai bước với Lombok
  - [x] Chọn JDK, và cách lùi khi Lombok crash
- [x] Hoàn thiện
  - [x] `plugin.json`, câu *Allow*, `README.md`
  - [x] Đo lại báo nhầm trên project thật Java 8, 17, 21, 25 (chỉ đọc)

Đo lại: 0 file báo nhầm trên 5 project (Java 8, 17, 21, 25), và bắt đủ lỗi cài thử. Khi kiểm tra, plugin dùng Lombok 1.18.46 của riêng nó thay cho bản cũ hơn của project, nên cả project dùng Lombok 1.16.6 cũng kiểm tra được kiểu. Chưa đo được các project cần kho thư viện nội bộ, vì lúc đo không truy cập được. Project dùng QueryDSL mà chưa compile lần nào thì báo thiếu các class `Q…`.

## 5. Ý tưởng, chưa làm

- Gợi ý thư viện cần thêm vào `pom.xml` khi import không tìm thấy.
- MapStruct, QueryDSL và các bộ sinh code khác ngoài Lombok: đợt này lấy class đã sinh trong `target`.
- Cảnh báo import thừa. Gradle.
