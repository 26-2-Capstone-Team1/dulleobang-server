package com.dulleobang.chat.service;

import com.dulleobang.chat.domain.*;
import com.dulleobang.chat.dto.ChatView;
import com.dulleobang.chat.mapper.ChatViewMapper;
import com.dulleobang.chat.repository.ChatRepository;
import com.dulleobang.user.service.PublicUserService;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import org.springframework.stereotype.Service;

@Service
public class ChatViewService {
  private final ChatRepository repository;
  private final ChatListingService listings;
  private final PublicUserService users;
  private final ChatViewMapper mapper;

  public ChatViewService(
      ChatRepository repository,
      ChatListingService listings,
      PublicUserService users,
      ChatViewMapper mapper) {
    this.repository = repository;
    this.listings = listings;
    this.users = users;
    this.mapper = mapper;
  }

  public Map<String, Object> message(ChatMessage message, boolean mobile) {
    String name = mobile ? displayName(message.sender()) : null;
    return mapper.message(message, mobile, name);
  }

  public ObjectNode summary(UUID actor, ChatRoom room, boolean mobile) {
    var activity = repository.activity(room.id(), actor);
    return render(actor, room, true, mobile, activity.latest(), activity.unreadCount(), List.of());
  }

  public ObjectNode detail(UUID actor, ChatRoom room, boolean mobile) {
    if (!mobile) {
      var activity = repository.activity(room.id(), actor);
      return render(actor, room, false, false, activity.latest(), activity.unreadCount(), List.of());
    }
    var messages = repository.messages(room.id());
    long readMark = repository.readMark(room.id(), actor);
    long unreadCount =
        messages.stream()
            .filter(m -> !m.sender().equals(actor) && m.sequence() > readMark)
            .count();
    return mobileDetail(actor, room, messages, unreadCount);
  }

  ObjectNode mobileDetail(UUID actor, ChatRoom room, List<ChatMessage> messages, long unreadCount) {
    ChatMessage last = messages.isEmpty() ? null : messages.getFirst();
    return render(actor, room, false, true, last, unreadCount, messages);
  }

  private ObjectNode render(
      UUID actor,
      ChatRoom room,
      boolean summary,
      boolean mobile,
      ChatMessage last,
      long unreadCount,
      List<ChatMessage> messages) {
    var listing = listings.get(actor, room, mobile);
    UUID counterpart = actor.equals(room.inquirer()) ? room.owner() : room.inquirer();
    var user = new LinkedHashMap<>(users.view(counterpart, false));
    user.remove("phone");
    var view = new ChatView(room, listing.value(), user, last, unreadCount, listing.live());
    List<Map<String, Object>> rendered = List.of();
    if (mobile && !summary) {
      var names = new HashMap<UUID, String>();
      names.put(counterpart, (String) user.get("displayName"));
      rendered =
          messages.reversed().stream()
              .map(m -> mapper.message(m, true, names.computeIfAbsent(m.sender(), this::displayName)))
              .toList();
    }
    return mapper.room(view, summary, mobile, rendered);
  }

  private String displayName(UUID user) {
    return (String) users.view(user, true).get("displayName");
  }
}
