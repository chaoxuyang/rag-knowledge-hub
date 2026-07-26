package com.knowledgehub.controller;

import com.knowledgehub.entity.DocumentStructureView;
import com.knowledgehub.service.DocumentStructureService;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v1/documents")
public class DocumentStructureController {

    private final DocumentStructureService documentStructureService;

    public DocumentStructureController(DocumentStructureService documentStructureService) {
        this.documentStructureService = documentStructureService;
    }

    @GetMapping("/{fileMd5}/structure")
    public List<DocumentStructureView> structure(
            @PathVariable String fileMd5, Authentication authentication) {
        return documentStructureService.getStructure(
                fileMd5, authentication == null ? null : authentication.getName());
    }
}
