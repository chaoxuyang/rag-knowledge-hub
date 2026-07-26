package com.knowledgehub.service;

import com.knowledgehub.entity.DocumentStructureView;
import com.knowledgehub.exception.CustomException;
import com.knowledgehub.model.FileUpload;
import com.knowledgehub.model.User;
import com.knowledgehub.repository.DocumentStructureNodeRepository;
import com.knowledgehub.repository.FileUploadRepository;
import com.knowledgehub.repository.UserRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
public class DocumentStructureService {

    private final DocumentStructureNodeRepository structureRepository;
    private final FileUploadRepository fileUploadRepository;
    private final UserRepository userRepository;
    private final OrgTagCacheService orgTagCacheService;

    public DocumentStructureService(
            DocumentStructureNodeRepository structureRepository,
            FileUploadRepository fileUploadRepository,
            UserRepository userRepository,
            OrgTagCacheService orgTagCacheService) {
        this.structureRepository = structureRepository;
        this.fileUploadRepository = fileUploadRepository;
        this.userRepository = userRepository;
        this.orgTagCacheService = orgTagCacheService;
    }

    public List<DocumentStructureView> getStructure(String fileMd5, String userIdentity) {
        User user = findUser(userIdentity);
        FileUpload file = fileUploadRepository.findByFileMd5(fileMd5)
                .orElseThrow(() -> new CustomException("文档不存在", HttpStatus.NOT_FOUND));
        boolean owner = file.getUserId().equals(user.getId().toString())
                || file.getUserId().equals(user.getUsername());
        boolean sameOrganization = file.getOrgTag() != null
                && orgTagCacheService.getUserEffectiveOrgTags(user.getUsername())
                .contains(file.getOrgTag());
        if (!owner && !file.isPublic() && !sameOrganization) {
            throw new CustomException("无权访问该文档结构", HttpStatus.FORBIDDEN);
        }
        return structureRepository.findByFileMd5OrderByOrderIndex(fileMd5).stream()
                .map(node -> new DocumentStructureView(
                        node.getNodeId(), node.getParentNodeId(), node.getNodeType(),
                        node.getOrderIndex(), node.getTitle(), node.getPath(),
                        node.getPageStart(), node.getPageEnd(), node.getSummary(),
                        node.getDocumentType(), node.getSemanticTags(), node.getEntities()))
                .toList();
    }

    private User findUser(String identity) {
        if (identity == null || identity.isBlank()) {
            throw new CustomException("用户未登录", HttpStatus.UNAUTHORIZED);
        }
        try {
            return userRepository.findById(Long.parseLong(identity))
                    .orElseThrow(() -> new CustomException(
                            "用户不存在", HttpStatus.NOT_FOUND));
        } catch (NumberFormatException ignored) {
            return userRepository.findByUsername(identity)
                    .orElseThrow(() -> new CustomException(
                            "用户不存在", HttpStatus.NOT_FOUND));
        }
    }
}
