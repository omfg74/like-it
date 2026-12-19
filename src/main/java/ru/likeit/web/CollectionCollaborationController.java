package ru.likeit.web;

import static ru.likeit.web.CollectionController.actor;
import static ru.likeit.web.CollectionController.caption;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import ru.likeit.data.CollectionCollaborationStore;
import ru.likeit.data.CollectionCollaborationStore.Invitation;
import ru.likeit.data.CollectionCollaborationStore.InvitePreview;
import ru.likeit.data.CollectionCollaborationStore.JoinResult;
import ru.likeit.data.CollectionCollaborationStore.Management;
import ru.likeit.data.CollectionStore.EditView;
import ru.likeit.data.CollectionStore.Summary;

@RestController
@RequestMapping(CollectionController.PATH)
public class CollectionCollaborationController {
    private static final Pattern INVITE_TOKEN = Pattern.compile(CollectionController.UUID_V4);
    private final CollectionCollaborationStore collections;

    public CollectionCollaborationController(CollectionCollaborationStore collections) {
        this.collections = collections;
    }

    @ModelAttribute
    void noStore(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, CacheControl.noStore().getHeaderValue());
    }

    @GetMapping("/{id}/collaboration")
    public Management management(HttpServletRequest request, @PathVariable long id) {
        return collections.management(actor(request), id);
    }

    @PostMapping("/{id}/invitation")
    public Invitation issue(HttpServletRequest request, @PathVariable long id) {
        return collections.issue(actor(request), id);
    }

    @DeleteMapping("/{id}/invitation")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void revoke(HttpServletRequest request, @PathVariable long id) {
        collections.revoke(actor(request), id);
    }

    @PostMapping("/invitations/preview")
    public InvitePreview preview(HttpServletRequest request, @RequestBody JsonNode body) {
        return collections.preview(actor(request), token(body));
    }

    @PostMapping("/invitations/accept")
    public JoinResult accept(HttpServletRequest request, @RequestBody JsonNode body) {
        return collections.accept(actor(request), token(body));
    }

    @GetMapping("/participating")
    public List<Summary> participating(HttpServletRequest request) {
        return collections.participating(actor(request));
    }

    @GetMapping("/{id}/participation")
    public EditView participation(HttpServletRequest request, @PathVariable long id) {
        return collections.participation(actor(request), id);
    }

    @DeleteMapping("/{id}/participation")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void leave(HttpServletRequest request, @PathVariable long id) {
        collections.leave(actor(request), id);
    }

    @PutMapping("/{id}/contributions/{itemId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void contribute(HttpServletRequest request, @PathVariable long id, @PathVariable long itemId,
            @RequestBody JsonNode body) {
        if (itemId <= 0 || !body.isObject()) throw new ApiException(400, "Некорректная карточка в подборке");
        collections.contribute(actor(request), id, itemId, caption(body));
    }

    @DeleteMapping("/{id}/contributions/{itemId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void removeContribution(HttpServletRequest request, @PathVariable long id, @PathVariable long itemId) {
        collections.removeContribution(actor(request), id, itemId);
    }

    @DeleteMapping("/{id}/members/{memberId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void removeMember(HttpServletRequest request, @PathVariable long id, @PathVariable long memberId) {
        collections.removeMember(actor(request), id, memberId);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> invalidJson() {
        return Map.of("error", "Некорректные данные подборки");
    }

    private static String token(JsonNode body) {
        JsonNode token = body.path("token");
        if (!token.isTextual() || !INVITE_TOKEN.matcher(token.textValue()).matches()) {
            throw new ApiException(400, "Некорректное приглашение");
        }
        return token.textValue();
    }
}
