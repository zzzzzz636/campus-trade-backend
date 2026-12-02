package com.campus.campus_trade_backend;

import com.microsoft.playwright.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/** 用受控响应固定发送回执与轮询的先后顺序，实际加载应用的原生 JS 模块。 */
@EnabledOnOs(OS.WINDOWS)
class MessagingCursorBrowserTests {
    @Test @Timeout(30)
    void sendingDoesNotSkipIncomingMessagesAndPreservesChronologicalOrder() {
        try (Harness harness = new Harness(List.of(10), List.of(10, 11), 12)) {
            harness.sendAndPoll();
            harness.page.waitForCondition(() -> harness.page.locator("[data-message-id='11']").count() == 1);
            assertEquals(List.of("10", "11", "12"), harness.visibleIds());
            assertTrue(harness.polls().get(0).endsWith("afterId=10"));
            harness.pollAgain();
            assertTrue(harness.polls().get(1).endsWith("afterId=12"));
            assertEquals(List.of("10", "11", "12"), harness.visibleIds());
        }
    }

    @Test @Timeout(30)
    void emptyConversationCatchesUpAcrossMultiplePagesAfterSending() {
        try (Harness harness = new Harness(List.of(), IntStream.rangeClosed(1, 150).boxed().toList(), 151)) {
            harness.sendAndPoll();
            harness.page.waitForCondition(() -> harness.visibleIds().size() == 151);
            assertEquals(IntStream.rangeClosed(1, 151).mapToObj(Integer::toString).toList(), harness.visibleIds());
            assertTrue(harness.polls().get(0).endsWith("afterId=0"));
            assertTrue(harness.polls().get(1).endsWith("afterId=100"));
        }
    }

    @Test @Timeout(30)
    void pageContainingOnlyAnAlreadyRenderedReceiptStillAdvancesCursor() {
        try (Harness harness = new Harness(List.of(10), List.of(10), 11)) {
            harness.sendAndPoll();
            harness.page.waitForCondition(() -> harness.polls().size() >= 1);
            // 让第一页响应处理完，再请求一次；回执已显示，第一页不产生新气泡。
            harness.page.waitForCondition(() -> harness.page.locator("#chat-poll-status").innerText().equals("新消息将自动显示"));
            harness.pollAgain();
            assertTrue(harness.polls().get(1).endsWith("afterId=11"));
            assertEquals(List.of("10", "11"), harness.visibleIds());
        }
    }

    private static class Harness implements AutoCloseable {
        final Playwright playwright;
        final Browser browser;
        final Page page;

        Harness(List<Integer> initial, List<Integer> pending, int sentId) {
            playwright = Playwright.create(new Playwright.CreateOptions()
                    .setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")));
            browser = playwright.chromium().launch(new BrowserType.LaunchOptions().setChannel("msedge").setHeadless(true));
            page = browser.newPage();
            page.setDefaultTimeout(10_000);
            Path staticRoot = Path.of("src/main/resources/static");
            page.route("http://localhost:39871/**", route -> {
                String path = URI.create(route.request().url()).getPath();
                try {
                    if (path.startsWith("/js/")) {
                        route.fulfill(new Route.FulfillOptions().setContentType("text/javascript")
                                .setBody(Files.readString(staticRoot.resolve(path.substring(1)))));
                    } else {
                        route.fulfill(new Route.FulfillOptions().setContentType("text/html").setBody("""
                            <body><div id="chat-overlay" hidden></div><div id="toast"></div>
                            <div id="chat-title"></div><div id="chat-context-kind"></div>
                            <div id="chat-context-title"></div><button id="chat-context"></button>
                            <button id="close-chat"></button><div id="chat-backdrop"></div>
                            <button id="load-older-messages"></button><div id="chat-messages"></div>
                            <div id="chat-poll-status"></div><div id="messages-pane"></div>
                            <div id="message-count"></div><div id="message-send-status"></div>
                            <form id="message-form"><textarea id="message-content" name="content"></textarea>
                            <button id="send-message" type="submit">发送</button></form></body>
                            """));
                    }
                } catch (Exception error) { throw new RuntimeException(error); }
            });
            page.navigate("http://localhost:39871/");
            page.evaluate("""
                async ({initial, pending, sentId}) => {
                  const msg = (id, mine=false) => ({id, conversationId:1, senderId:mine?1:2,
                    content:'message-'+id, mine, sentAt:'2026-12-01T12:00:00Z'});
                  const conversation = {id:1, contextType:'PRODUCT', contextId:1, otherNickname:'卖家'};
                  window.polls=[];
                  window.allowPolling=false;
                  Object.defineProperty(document,'hidden',{configurable:true,get:()=>!window.allowPolling});
                  const messages=pending.map(id=>msg(id));
                  window.fetch = async (path, options={}) => {
                    let data;
                    if(path === '/api/conversations' && options.method === 'POST') data=conversation;
                    else if(path.includes('/messages') && options.method === 'POST') {
                      const sent=msg(sentId,true); messages.push(sent); data=sent;
                    } else if(path.includes('/messages')) {
                      if(path.includes('afterId=')) {
                        window.polls.push(path);
                        const after=Number(new URL(path,location.origin).searchParams.get('afterId'));
                        const remaining=messages.filter(m=>m.id>after).sort((a,b)=>a.id-b.id);
                        data={items:remaining.slice(0,100),hasMore:remaining.length>100};
                      } else data={items:initial.map(id=>msg(id)),hasMore:false};
                    } else if(path.includes('/read')) data={};
                    else data=[];
                    return new Response(JSON.stringify(data),{status:200});
                  };
                  const messaging=await import('/js/messaging.js');
                  messaging.bindMessagingEvents();
                  await messaging.openConversation('PRODUCT',1);
                }
                """, Map.of("initial", initial, "pending", pending, "sentId", sentId));
        }

        void sendAndPoll() {
            page.locator("#message-content").fill("发送测试");
            page.locator("#send-message").click();
            page.waitForCondition(() -> page.locator("#message-send-status").innerText().equals("已发送"));
            page.evaluate("window.allowPolling=true; document.dispatchEvent(new Event('visibilitychange'))");
        }

        void pollAgain() {
            int previous = polls().size();
            page.evaluate("document.dispatchEvent(new Event('visibilitychange'))");
            page.waitForCondition(() -> polls().size() > previous);
        }

        @SuppressWarnings("unchecked")
        List<String> visibleIds() {
            return (List<String>) page.locator("#chat-messages .message-bubble")
                    .evaluateAll("nodes=>nodes.map(node=>node.dataset.messageId)");
        }

        @SuppressWarnings("unchecked")
        List<String> polls() { return (List<String>) page.evaluate("window.polls"); }

        @Override public void close() {
            browser.close();
            playwright.close();
        }
    }
}
