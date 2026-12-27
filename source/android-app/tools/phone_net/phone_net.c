#include <furi.h>
#include <gui/gui.h>
#include <input/input.h>
#include <furi_hal_serial.h>
#include <furi_hal_serial_control.h>
#include <string.h>
#include <stdio.h>

#define RX_CAP 192

typedef struct {
    FuriHalSerialHandle* serial;
    volatile uint8_t rx[RX_CAP];
    volatile uint16_t rx_len;
    volatile bool line_ready;
    char line[RX_CAP];
    char status[96];
    char body[96];
    bool busy;
} PhoneNet;

/* Serial RX runs in the LPUART interrupt. Flipper forbids heap use there. */
static void phone_net_rx(FuriHalSerialHandle* handle, FuriHalSerialRxEvent event, void* context) {
    PhoneNet* app = context;
    if((event & FuriHalSerialRxEventData) == 0) return;
    while(furi_hal_serial_async_rx_available(handle)) {
        uint8_t b = furi_hal_serial_async_rx(handle);
        if(app->line_ready) continue;
        if(b == '\n') {
            uint16_t n = app->rx_len;
            if(n >= RX_CAP) n = RX_CAP - 1;
            for(uint16_t i = 0; i < n; i++) app->line[i] = (char)app->rx[i];
            app->line[n] = 0;
            app->rx_len = 0;
            app->line_ready = true;
        } else if(b != '\r' && app->rx_len + 1 < RX_CAP) {
            app->rx[app->rx_len++] = b;
        }
    }
}

static void phone_net_send(PhoneNet* app, const char* cmd) {
    app->busy = true;
    furi_hal_serial_tx(app->serial, (const uint8_t*)cmd, strlen(cmd));
}

static void phone_net_take_line(PhoneNet* app) {
    if(!app->line_ready) return;
    const char* text = app->line;
    if(strncmp(text, "WIFI ", 5) == 0) {
        snprintf(app->status, sizeof(app->status), "%.95s", text + 5);
    } else if(text[0]) {
        snprintf(app->body, sizeof(app->body), "%.95s", text);
    }
    app->line_ready = false;
    app->busy = false;
}

static void phone_net_draw(Canvas* canvas, void* context) {
    PhoneNet* app = context;
    canvas_clear(canvas);
    canvas_set_font(canvas, FontPrimary);
    canvas_draw_str(canvas, 2, 12, "Phone Net");
    canvas_set_font(canvas, FontSecondary);
    canvas_draw_str(canvas, 2, 26, app->status[0] ? app->status : "Waiting for phone WiFi");
    canvas_draw_str(canvas, 2, 40, app->body[0] ? app->body : "OK: refresh  Right: HTTP");
    if(app->busy) canvas_draw_str(canvas, 2, 54, "Working...");
}

static void phone_net_input(InputEvent* event, void* context) {
    furi_message_queue_put((FuriMessageQueue*)context, event, 0);
}

int32_t phone_net_app(void* p) {
    UNUSED(p);
    PhoneNet* app = malloc(sizeof(PhoneNet));
    memset(app, 0, sizeof(PhoneNet));
    snprintf(app->status, sizeof(app->status), "Opening UART");

    app->serial = furi_hal_serial_control_acquire(FuriHalSerialIdLpuart);
    if(!app->serial) {
        snprintf(app->status, sizeof(app->status), "UART busy");
    } else {
        furi_hal_serial_init(app->serial, 115200);
        furi_hal_serial_async_rx_start(app->serial, phone_net_rx, app, false);
        phone_net_send(app, "WIFI?\n");
    }

    FuriMessageQueue* queue = furi_message_queue_alloc(8, sizeof(InputEvent));
    ViewPort* view = view_port_alloc();
    view_port_draw_callback_set(view, phone_net_draw, app);
    view_port_input_callback_set(view, phone_net_input, queue);
    Gui* gui = furi_record_open(RECORD_GUI);
    gui_add_view_port(gui, view, GuiLayerFullscreen);

    InputEvent event;
    bool running = true;
    while(running) {
        phone_net_take_line(app);
        if(furi_message_queue_get(queue, &event, 200) == FuriStatusOk &&
           event.type == InputTypeShort) {
            if(event.key == InputKeyBack) running = false;
            else if(event.key == InputKeyOk && app->serial) phone_net_send(app, "WIFI?\n");
            else if(event.key == InputKeyRight && app->serial)
                phone_net_send(app, "GET http://example.com/\n");
        }
        view_port_update(view);
    }

    if(app->serial) {
        furi_hal_serial_async_rx_stop(app->serial);
        furi_hal_serial_deinit(app->serial);
        furi_hal_serial_control_release(app->serial);
    }
    gui_remove_view_port(gui, view);
    furi_record_close(RECORD_GUI);
    view_port_free(view);
    furi_message_queue_free(queue);
    free(app);
    return 0;
}
