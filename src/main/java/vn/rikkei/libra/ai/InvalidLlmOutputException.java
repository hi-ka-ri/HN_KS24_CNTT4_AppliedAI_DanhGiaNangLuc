package vn.rikkei.libra.ai;

/**
 * Ngoại lệ nội bộ biểu thị đầu ra từ LLM không đúng định dạng JSON mong đợi.
 */
class InvalidLlmOutputException extends RuntimeException {
    InvalidLlmOutputException(String message) {
        super(message);
    }

    InvalidLlmOutputException(String message, Throwable cause) {
        super(message, cause);
    }
}
