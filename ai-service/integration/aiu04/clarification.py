"""Decision context for the existing audit call; no extra provider call/form."""
import re

GUIDANCE='''
CHỌN CÂU HỎI TƯ VẤN TIẾP THEO:
Giữ nguyên mọi quy tắc kiểm chứng SKU ở trên. Sau đối chiếu, dùng clarification_context để quyết định question.
Khi khách mới nêu loại hàng hoặc nhu cầu vẫn rộng, hãy chủ động chọn một thông tin chưa biết có ích nhất để thu hẹp lựa chọn từ các ứng viên thực tế. Không mặc định chỉ hỏi giá: cân nhắc công dụng cụ thể, ưu tiên hoặc khác biệt có bằng chứng trong các field sản phẩm. Không hỏi lần lượt theo danh sách slot, không tự tạo thuộc tính hay khẳng định sản phẩm đáp ứng điều chưa có bằng chứng.
Hỏi đúng một câu ngắn, dễ trả lời, phù hợp loại hàng. Có thể nêu lựa chọn nếu có bằng chứng trong ứng viên; không tự suy lời khuyên kỹ thuật, khả năng tương thích hoặc mức giá từ kiến thức ngoài.
Không hỏi lại thông tin đã có trong needs, đã hỏi gần đây hoặc khách đã bỏ/không quan tâm. Một câu trả lời ngân sách không đồng nghĩa các nhu cầu khác đã đủ rõ. Khi khách yêu cầu xem mẫu khác, không hỏi thêm, hết remaining_questions, hoặc không có thông tin hữu ích để phân biệt, trả question=null.
Không thay đổi cách đánh giá items để cố tạo câu hỏi. Câu hỏi và bằng chứng SKU là hai quyết định riêng.'''


def context(state,message):
    return dict(remaining_questions=max(0,2-state['questions']),asked=state['asked'],
        recent_questions=[m['content'].split('\n\n')[-1][:400] for m in state['history'][-6:]
            if m['role']=='assistant' and m['content'].endswith('?')],
        no_more_questions=bool(re.search(r'không (?:cần )?hỏi thêm|đừng hỏi|khong hoi them',message,re.I)))
