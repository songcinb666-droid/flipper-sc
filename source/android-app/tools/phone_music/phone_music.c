#include <furi.h>
#include <gui/gui.h>
#include <input/input.h>
#include <furi_hal_serial.h>
#include <furi_hal_serial_control.h>
#include <string.h>
#include <stdio.h>

#define RX_CAP 96

typedef struct {
    FuriHalSerialHandle* serial;
    volatile uint8_t rx[RX_CAP];
    volatile uint16_t rx_len;
    volatile bool line_ready;
    char line[RX_CAP];
    char status[22];
    uint8_t selected;
} PhoneMusic;

static const char* titles[] = {"Test tone", "User song"};
static const char* files[] = {"flipper_sc_test.mp3", "user-song.mp3"};

static void phone_music_rx(FuriHalSerialHandle* handle, FuriHalSerialRxEvent event, void* context) {
    PhoneMusic* app = context;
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

static void phone_music_send(PhoneMusic* app, const char* cmd) {
    furi_hal_serial_tx(app->serial, (const uint8_t*)cmd, strlen(cmd));
}

static void phone_music_draw(Canvas* canvas, void* context) {
    PhoneMusic* app = context;
    canvas_clear(canvas);
    canvas_set_font(canvas, FontPrimary);
    canvas_draw_str(canvas, 2, 12, "Phone Music");
    canvas_set_font(canvas, FontSecondary);
    for(uint8_t i = 0; i < 2; i++) {
        char line[24];
        snprintf(line, sizeof(line), "%c%s", i == app->selected ? '>' : ' ', titles[i]);
        canvas_draw_str(canvas, 2, 28 + i * 12, line);
    }
    canvas_draw_str(canvas, 2, 56, app->status);
}

static void phone_music_input(InputEvent* event, void* context) {
    furi_message_queue_put((FuriMessageQueue*)context, event, 0);
}

int32_t phone_music_app(void* p) {
    UNUSED(p);
    PhoneMusic* app = malloc(sizeof(PhoneMusic));
    memset(app, 0, sizeof(PhoneMusic));
    snprintf(app->status, sizeof(app->status), "OK play Right stop");

    app->serial = furi_hal_serial_control_acquire(FuriHalSerialIdLpuart);
    if(app->serial) {
        furi_hal_serial_init(app->serial, 115200);
        furi_hal_serial_async_rx_start(app->serial, phone_music_rx, app, false);
    } else {
        snprintf(app->status, sizeof(app->status), "UART busy");
    }

    FuriMessageQueue* queue = furi_message_queue_alloc(8, sizeof(InputEvent));
    ViewPort* view = view_port_alloc();
    view_port_draw_callback_set(view, phone_music_draw, app);
    view_port_input_callback_set(view, phone_music_input, queue);
    Gui* gui = furi_record_open(RECORD_GUI);
    gui_add_view_port(gui, view, GuiLayerFullscreen);

    InputEvent event;
    bool running = true;
    while(running) {
        if(app->line_ready) {
            snprintf(app->status, sizeof(app->status), "%.21s", app->line);
            app->line_ready = false;
        }
        if(furi_message_queue_get(queue, &event, 150) == FuriStatusOk &&
           event.type == InputTypeShort) {
            if(event.key == InputKeyBack) running = false;
            else if(event.key == InputKeyDown && app->selected < 1) app->selected++;
            else if(event.key == InputKeyUp && app->selected > 0) app->selected--;
            else if(event.key == InputKeyOk && app->serial) {
                char cmd[40];
                snprintf(cmd, sizeof(cmd), "PLAY %s\n", files[app->selected]);
                phone_music_send(app, cmd);
            } else if(event.key == InputKeyRight && app->serial) phone_music_send(app, "STOP\n");
        }
        view_port_update(view);
    }

    if(app->serial) {
        phone_music_send(app, "STOP\n");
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
