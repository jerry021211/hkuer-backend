package com.hkuer.hkuer.service.impl.userface;

import com.hkuer.hkuer.common.Result;
import com.hkuer.hkuer.entity.DTO.BoardInsertRequest;
import com.hkuer.hkuer.entity.PO.Board;
import com.hkuer.hkuer.entity.PO.User;
import com.hkuer.hkuer.exception.BusinessException;
import com.hkuer.hkuer.mapper.userface.BoardMapper;
import com.hkuer.hkuer.mapper.userface.UserMapper;
import com.hkuer.hkuer.service.userface.BoardService;
import com.hkuer.hkuer.utils.SnowflakeIdGenerator;
import com.hkuer.hkuer.utils.UserContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Slf4j
@RequiredArgsConstructor
public class BoardServiceImpl implements BoardService {
    @org.springframework.beans.factory.annotation.Autowired
    private SnowflakeIdGenerator idGenerator;
    private final BoardMapper boardMapper;
    private final UserMapper userMapper;

    @Override
    @Transactional
    public Result insertBoard(BoardInsertRequest request){
        String userId = UserContext.getCurrentUserId();
        User operator = userId == null ? null : userMapper.selectById(userId);
        if (operator == null || !Integer.valueOf(1).equals(operator.getUsertype())) {
            throw new BusinessException("403", "需要管理员权限");
        }
        String slug = request == null || request.getSlug() == null ? "" : request.getSlug().trim();
        String name = request == null || request.getName() == null ? "" : request.getName().trim();
        if (slug.isEmpty() || slug.length() > 64 || !slug.matches("[A-Za-z0-9_-]+") || name.isEmpty() || name.length() > 64) {
            throw new BusinessException("400", "板块标识或名称格式不正确");
        }

        Long boardId = idGenerator.nextId();
        Board board = new Board();
        board.setId(boardId);
        board.setSlug(slug);
        board.setName(name);
        boardMapper.insert(board);
        return Result.success("上传成功");
    }

}
