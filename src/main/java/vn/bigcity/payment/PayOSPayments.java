package vn.bigcity.payment;

import com.fasterxml.jackson.core.type.TypeReference;
import vn.bigcity.config.AppConfig;
import vn.bigcity.json.Json;
import vn.bigcity.resident.ResidentRequests;
import vn.payos.PayOS;
import vn.payos.core.ClientOptions;
import vn.payos.exception.APIException;
import vn.payos.exception.PayOSException;
import vn.payos.model.v2.paymentRequests.CreatePaymentLinkRequest;
import vn.payos.model.v2.paymentRequests.PaymentLink;
import vn.payos.model.v2.paymentRequests.PaymentLinkStatus;
import vn.payos.model.webhooks.WebhookData;

import java.io.IOException;
import java.net.URI;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;

/**
 * Tạo link, hủy và đối soát đơn nạp với payOS. Trạng thái tiền luôn lấy từ API payOS theo mã đơn
 * đã lưu; webhook và URL quay về chỉ dùng để kích hoạt đối soát sớm hơn.
 */
public final class PayOSPayments {
    /** Mã lỗi payOS: đơn thanh toán đã tồn tại (link được tạo ở lần gọi trước). */
    private static final String ORDER_EXISTS = "231";
    private final ResidentRequests requests;
    private final String origin;
    private final PayOS payos;

    private PayOSPayments(ResidentRequests requests, String origin, PayOS payos) {
        this.requests = requests;
        this.origin = origin;
        this.payos = payos;
    }

    public boolean enabled() {
        return payos != null;
    }

    public static PayOSPayments fromConfig(AppConfig config, ResidentRequests requests) {
        if (config.payosClientId.isBlank() || config.payosApiKey.isBlank() || config.payosChecksumKey.isBlank()) {
            return new PayOSPayments(requests, config.origin, null);
        }
        PayOS payos = new PayOS(ClientOptions.builder().clientId(config.payosClientId).apiKey(config.payosApiKey)
                .checksumKey(config.payosChecksumKey).baseURL(config.payosBaseUrl).timeoutMs(8_000)
                .maxRetries(0).logLevel(ClientOptions.LogLevel.NONE).build());
        return new PayOSPayments(requests, config.origin, payos);
    }

    public void syncDeposits() {
        try {
            for (Properties deposit : requests.listRequests(null, "deposit").reversed()) {
                if (!"payos".equals(deposit.getProperty("provider")) || !"pending".equals(deposit.getProperty("status"))) continue;
                syncSafely(deposit);
            }
        } catch (IOException failure) {
            System.err.println("Không thể đọc danh sách nạp tiền payOS: " + failure.getMessage());
        }
    }

    /** Đối soát ngay một đơn (sau khi người chơi quay về hoặc nhận webhook). */
    public void syncOne(String id) throws IOException {
        if (!enabled()) return;
        Properties deposit = requests.read(id);
        if (deposit != null && "payos".equals(deposit.getProperty("provider")) && "pending".equals(deposit.getProperty("status"))) {
            syncSafely(deposit);
        }
    }

    /**
     * Xác thực chữ ký webhook bằng checksum key. Dữ liệu webhook không được dùng để cộng tiền:
     * Java đối soát lại với API payOS theo mã đơn.
     */
    public void handleWebhook(byte[] body) throws IOException {
        if (!enabled()) throw new vn.bigcity.RequestError(503, "payOS chưa được cấu hình.");
        WebhookData data;
        try {
            Map<String, Object> payload = Json.MAPPER.readValue(body, new TypeReference<Map<String, Object>>() {});
            data = payos.webhooks().verify(payload);
        } catch (PayOSException | IOException | IllegalArgumentException failure) {
            throw new vn.bigcity.RequestError(400, "Chữ ký webhook không hợp lệ.");
        }
        if (data != null && data.getOrderCode() != null) syncOne("payos-" + data.getOrderCode());
    }

    private void syncSafely(Properties deposit) {
        try {
            syncDeposit(deposit);
        } catch (RuntimeException | IOException failure) {
            System.err.println("payOS " + deposit.getProperty("id") + ": " + failure.getClass().getSimpleName()
                    + " " + Objects.toString(failure.getMessage(), ""));
        }
    }

    private void syncDeposit(Properties deposit) throws IOException {
        String id = deposit.getProperty("id");
        long orderCode = Long.parseLong(deposit.getProperty("reference"));
        long amount = Long.parseLong(deposit.getProperty("amount"));
        long expiresAt = Long.parseLong(deposit.getProperty("expiresAt"));
        boolean hasLink = deposit.containsKey("linkId");
        boolean cancelRequested = "true".equals(deposit.getProperty("cancelRequested"));
        if (!hasLink && !cancelRequested && now() < expiresAt) {
            try {
                String returnUrl = origin + "/?wallet=" + id;
                String description = Long.toString(orderCode, 36).toUpperCase(Locale.ROOT);
                var link = payos.paymentRequests().create(CreatePaymentLinkRequest.builder()
                        .orderCode(orderCode).amount(amount).description(description)
                        .returnUrl(returnUrl).cancelUrl(returnUrl).expiredAt(expiresAt).build());
                if (!Objects.equals(link.getOrderCode(), orderCode) || !Objects.equals(link.getAmount(), amount)
                        || !"VND".equals(link.getCurrency())) {
                    throw new IOException("Unexpected payOS checkout");
                }
                validateCheckout(link.getPaymentLinkId(), link.getCheckoutUrl());
                requests.saveCheckout(id, link.getPaymentLinkId(), link.getCheckoutUrl());
                return;
            } catch (APIException failure) {
                String code = failure.getErrorCode().orElse("");
                int status = failure.getStatusCode().orElse(0);
                boolean serverSide = status >= 500 || status == 429;
                if (!code.equals(ORDER_EXISTS) && !serverSide && (status >= 400 || !code.isEmpty())) {
                    // payOS từ chối dữ liệu hoặc khóa API: không thử lại, giải phóng để tạo đơn mới.
                    requests.saveDepositError(id, "payOS từ chối tạo link" + (code.isEmpty() ? "" : " (mã " + code + ")")
                            + ". Vui lòng thử lại hoặc liên hệ hỗ trợ.", true);
                    System.err.println("payOS create " + id + ": " + status + " " + code + " "
                            + failure.getErrorDesc().orElse(""));
                    return;
                }
                requests.saveDepositError(id, "Đang kết nối lại với payOS…", false);
            } catch (PayOSException createFailure) {
                // Yêu cầu có thể đã thành công trước khi mất kết nối: tra lại theo mã đơn bên dưới.
                requests.saveDepositError(id, "Đang kết nối lại với payOS…", false);
            }
        }
        PaymentLink link;
        try {
            link = payos.paymentRequests().get(orderCode);
        } catch (APIException failure) {
            boolean missing = failure.getStatusCode().filter(code -> code == 404).isPresent()
                    || failure.getErrorCode().filter(code -> code.equals("101")).isPresent();
            if (!hasLink && missing && (cancelRequested || now() >= expiresAt)) {
                requests.saveDepositState(id, cancelRequested ? "cancelled" : "expired", 0, "", "");
                return;
            }
            throw failure;
        } catch (PayOSException failure) {
            if (!hasLink && now() >= expiresAt + 86_400) {
                // Không liên lạc được payOS suốt một ngày sau hạn và chưa từng có link: đóng đơn.
                requests.saveDepositState(id, "expired", 0, "", "");
                return;
            }
            throw failure;
        }
        if (cancelRequested && link.getStatus() == PaymentLinkStatus.PENDING
                && Objects.equals(link.getAmountPaid(), 0L)
                && Objects.equals(link.getOrderCode(), orderCode) && Objects.equals(link.getAmount(), amount)
                && (!hasLink || Objects.equals(link.getId(), deposit.getProperty("linkId")))) {
            link = payos.paymentRequests().cancel(orderCode, "BIG CITY: User requested cancellation");
        }
        if (!Objects.equals(link.getOrderCode(), orderCode) || !Objects.equals(link.getAmount(), amount)
                || link.getId() == null || !link.getId().matches("[a-fA-F0-9]{32}")
                || (hasLink && !link.getId().equals(deposit.getProperty("linkId")))
                || link.getAmountPaid() == null || link.getAmountPaid() < 0 || link.getStatus() == null) {
            throw new IOException("Unexpected payOS payment details");
        }
        String status = switch (link.getStatus()) {
            case PAID -> link.getAmountPaid() == amount && Objects.equals(link.getAmountRemaining(), 0L)
                    ? "approved" : "payment_review";
            case CANCELLED, EXPIRED, FAILED -> link.getAmountPaid() > 0 ? "payment_review" : switch (link.getStatus()) {
                case CANCELLED -> "cancelled";
                case EXPIRED -> "expired";
                default -> "failed";
            };
            default -> "pending";
        };
        requests.saveDepositState(id, status, link.getAmountPaid(), link.getId(),
                "https://pay.payos.vn/web/" + link.getId());
    }

    private static void validateCheckout(String linkId, String checkout) throws IOException {
        URI uri = URI.create(checkout == null ? "" : checkout);
        if (linkId == null || !linkId.matches("[a-fA-F0-9]{32}") || !"https".equals(uri.getScheme())
                || !"pay.payos.vn".equals(uri.getHost()) || uri.getUserInfo() != null || uri.getPort() != -1) {
            throw new IOException("Invalid payOS checkout URL");
        }
    }

    private static long now() { return System.currentTimeMillis() / 1000; }
}
