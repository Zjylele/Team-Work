package com.teamwork.backend.agent;

import com.teamwork.backend.common.ApiException;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.web.multipart.MultipartFile;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import java.io.IOException;
import java.io.StringWriter;
import java.io.Writer;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.zip.ZipInputStream;

final class DraftMaterial {
    static final int MAX_TEXT = 40_000;
    private static final int MAX_FILE = 10 * 1024 * 1024;
    private static final int MAX_ENTRY = 12 * 1024 * 1024;
    private static final String WORD_NS = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";

    String extract(MultipartFile file, String text) {
        StringBuilder result = new StringBuilder();
        if (text != null && !text.isBlank()) {
            append(result, "【来源：粘贴正文】\n" + text.strip() + "\n");
        }
        if (file != null && !file.isEmpty()) {
            if (file.getSize() > MAX_FILE) {
                throw invalid("文件超过 10 MiB，请拆分后上传。");
            }
            String filename = file.getOriginalFilename();
            String extension = filename == null ? "" : filename.substring(filename.lastIndexOf('.') + 1)
                    .toLowerCase(Locale.ROOT);
            append(result, "【来源：上传 " + switch (extension) {
                case "md", "markdown" -> "Markdown";
                case "txt" -> "TXT";
                case "pdf" -> "PDF";
                case "docx" -> "DOCX";
                default -> throw invalid("请上传 Markdown、TXT、DOCX 或带文本层的 PDF。");
            } + "】\n");
            try {
                String extracted = switch (extension) {
                    case "pdf" -> pdf(file);
                    case "docx" -> docx(file);
                    default -> plainText(file);
                };
                if (extracted.isBlank()) {
                    throw invalid("文件没有可提取文字，请改传带文本层的文件或粘贴正文。");
                }
                append(result, extracted.strip());
            } catch (InvalidPasswordException encrypted) {
                throw invalid("文件已加密，请解密后上传或粘贴正文。");
            } catch (IOException | XMLStreamException malformed) {
                throw invalid("无法读取文件，请检查格式、加密状态或改为粘贴正文。");
            }
        } else if (file != null && file.getOriginalFilename() != null && !file.getOriginalFilename().isBlank()) {
            throw invalid("文件为空，请改传文件或粘贴正文。");
        }
        if (result.isEmpty()) {
            throw invalid("请上传文件或粘贴项目材料。");
        }
        return result.toString().replace("\r\n", "\n").replace('\r', '\n').strip();
    }

    private static String plainText(MultipartFile file) throws IOException {
        String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(file.getBytes())).toString();
        if (text.codePoints().anyMatch(cp -> Character.isISOControl(cp) && cp != '\n' && cp != '\r' && cp != '\t')) {
            throw invalid("文件包含非文本内容，请上传 UTF-8 文本。");
        }
        return text.startsWith("\uFEFF") ? text.substring(1) : text;
    }

    private static String pdf(MultipartFile file) throws IOException {
        try (var doc = Loader.loadPDF(file.getBytes())) {
            if (doc.isEncrypted()) {
                throw invalid("文件已加密，请解密后上传或粘贴正文。");
            }
            if (doc.getNumberOfPages() > 150) {
                throw invalid("PDF 超过 150 页，请拆分后上传。");
            }
            var stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            StringBuilder result = new StringBuilder();
            int empty = 0;
            for (int page = 1; page <= doc.getNumberOfPages(); page++) {
                stripper.setStartPage(page);
                stripper.setEndPage(page);
                StringWriter text = new StringWriter();
                stripper.writeText(doc, new Writer() {
                    @Override public void write(char[] chars, int start, int length) {
                        if (length > MAX_TEXT - text.getBuffer().length() - result.length()) {
                            throw textLimit();
                        }
                        text.write(chars, start, length);
                    }

                    @Override public void flush() {}
                    @Override public void close() {}
                });
                if (text.toString().isBlank()) {
                    empty++;
                } else {
                    append(result, "【第 " + page + " 页】\n" + text + "\n");
                }
            }
            if (!result.isEmpty()) {
                append(result, "【提示：请对照原 PDF 核对表格与阅读顺序。"
                        + (empty == 0 ? "" : " 有 " + empty + " 页无可提取文字。") + "】");
            }
            return result.toString();
        }
    }

    private static String docx(MultipartFile file) throws IOException, XMLStreamException {
        try (var zip = new ZipInputStream(file.getInputStream())) {
            int expanded = 0;
            int entries = 0;
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                if (++entries > 500) {
                    throw invalid("DOCX 内部条目过多，请拆分或粘贴正文。");
                }
                byte[] bytes = zip.readNBytes(MAX_ENTRY - expanded + 1);
                expanded += bytes.length;
                if (expanded > MAX_ENTRY) {
                    throw invalid("DOCX 解压内容过大，请拆分或粘贴正文。");
                }
                if ("word/document.xml".equals(entry.getName())) {
                    return wordDocument(bytes);
                }
            }
            throw invalid("无法读取 DOCX 正文，请检查文件格式或加密状态。");
        }
    }

    private static String wordDocument(byte[] bytes) throws XMLStreamException {
        var factory = XMLInputFactory.newFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        var reader = factory.createXMLStreamReader(new java.io.ByteArrayInputStream(bytes));
        StringBuilder result = new StringBuilder();
        boolean table = false;
        int cellDepth = 0;
        try {
            if (reader.nextTag() != XMLStreamConstants.START_ELEMENT
                    || !WORD_NS.equals(reader.getNamespaceURI()) || !"document".equals(reader.getLocalName())) {
                throw invalid("无法读取 DOCX 正文，请核对文件格式。");
            }
            while (reader.hasNext()) {
                int event = reader.next();
                if (event == XMLStreamConstants.DTD || event == XMLStreamConstants.ENTITY_REFERENCE) {
                    throw invalid("DOCX 正文包含不支持的 XML 内容。");
                }
                if (event == XMLStreamConstants.START_ELEMENT && WORD_NS.equals(reader.getNamespaceURI())) {
                    switch (reader.getLocalName()) {
                        case "t" -> append(result, reader.getElementText());
                        case "tbl" -> table = true;
                        case "tc" -> cellDepth++;
                        case "tab" -> append(result, "\t");
                        case "br" -> append(result, cellDepth == 0 ? "\n" : " ");
                        default -> {}
                    }
                } else if (event == XMLStreamConstants.END_ELEMENT && WORD_NS.equals(reader.getNamespaceURI())) {
                    switch (reader.getLocalName()) {
                        case "p" -> append(result, cellDepth == 0 ? "\n" : " ");
                        case "tr" -> append(result, "\n");
                        case "tc" -> {
                            cellDepth--;
                            append(result, " | ");
                        }
                        default -> {}
                    }
                }
            }
        } finally {
            reader.close();
        }
        if (table && !result.toString().replace("|", "").isBlank()) {
            append(result, "\n【提示：请对照原 DOCX 核对表格，尤其是合并及嵌套单元格。】");
        }
        return result.toString().replaceAll(" \\| (?=\\n|$)", "");
    }

    private static void append(StringBuilder result, String text) {
        if (text.length() > MAX_TEXT - result.length()) {
            throw textLimit();
        }
        result.append(text);
    }

    private static ApiException textLimit() {
        return invalid("正文超过 40,000 字符，请拆分材料。");
    }

    private static ApiException invalid(String message) {
        return new ApiException(400, message);
    }
}
