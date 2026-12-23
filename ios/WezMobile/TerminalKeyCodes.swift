import Foundation
import UIKit

enum TerminalKeyCodes {
    // Android-compatible modifier bitmasks matching wezmobile-core
    static let META_SHIFT_ON: Int32 = 0x01
    static let META_ALT_ON: Int32 = 0x02
    static let META_CTRL_ON: Int32 = 0x1000

    // Android-compatible keycodes matching wezmobile-core
    static let KEYCODE_ENTER: Int32 = 66
    static let KEYCODE_TAB: Int32 = 61
    static let KEYCODE_DEL: Int32 = 67
    static let KEYCODE_FORWARD_DEL: Int32 = 112
    static let KEYCODE_ESCAPE: Int32 = 111
    static let KEYCODE_DPAD_UP: Int32 = 19
    static let KEYCODE_DPAD_DOWN: Int32 = 20
    static let KEYCODE_DPAD_LEFT: Int32 = 21
    static let KEYCODE_DPAD_RIGHT: Int32 = 22
    static let KEYCODE_MOVE_HOME: Int32 = 122
    static let KEYCODE_MOVE_END: Int32 = 123
    static let KEYCODE_PAGE_UP: Int32 = 92
    static let KEYCODE_PAGE_DOWN: Int32 = 93
    static let KEYCODE_INSERT: Int32 = 124
    static let KEYCODE_F1: Int32 = 131
    static let KEYCODE_F2: Int32 = 132
    static let KEYCODE_F3: Int32 = 133
    static let KEYCODE_F4: Int32 = 134
    static let KEYCODE_F5: Int32 = 135
    static let KEYCODE_F6: Int32 = 136
    static let KEYCODE_F7: Int32 = 137
    static let KEYCODE_F8: Int32 = 138
    static let KEYCODE_F9: Int32 = 139
    static let KEYCODE_F10: Int32 = 140
    static let KEYCODE_F11: Int32 = 141
    static let KEYCODE_F12: Int32 = 142

    static func metaState(from flags: UIKeyModifierFlags) -> Int32 {
        var meta: Int32 = 0
        if flags.contains(.shift) {
            meta |= META_SHIFT_ON
        }
        if flags.contains(.alternate) {
            meta |= META_ALT_ON
        }
        if flags.contains(.control) {
            meta |= META_CTRL_ON
        }
        return meta
    }

    static func map(usage: UIKeyboardHIDUsage, modifiers: UIKeyModifierFlags) -> (keyCode: Int32, metaState: Int32)? {
        let keyCode: Int32
        switch usage {
        case .keyboardReturnOrEnter, .keypadEnter:
            keyCode = KEYCODE_ENTER
        case .keyboardTab:
            keyCode = KEYCODE_TAB
        case .keyboardDeleteOrBackspace:
            keyCode = KEYCODE_DEL
        case .keyboardDeleteForward:
            keyCode = KEYCODE_FORWARD_DEL
        case .keyboardEscape:
            keyCode = KEYCODE_ESCAPE
        case .keyboardUpArrow:
            keyCode = KEYCODE_DPAD_UP
        case .keyboardDownArrow:
            keyCode = KEYCODE_DPAD_DOWN
        case .keyboardLeftArrow:
            keyCode = KEYCODE_DPAD_LEFT
        case .keyboardRightArrow:
            keyCode = KEYCODE_DPAD_RIGHT
        case .keyboardHome:
            keyCode = KEYCODE_MOVE_HOME
        case .keyboardEnd:
            keyCode = KEYCODE_MOVE_END
        case .keyboardPageUp:
            keyCode = KEYCODE_PAGE_UP
        case .keyboardPageDown:
            keyCode = KEYCODE_PAGE_DOWN
        case .keyboardInsert:
            keyCode = KEYCODE_INSERT
        case .keyboardF1:
            keyCode = KEYCODE_F1
        case .keyboardF2:
            keyCode = KEYCODE_F2
        case .keyboardF3:
            keyCode = KEYCODE_F3
        case .keyboardF4:
            keyCode = KEYCODE_F4
        case .keyboardF5:
            keyCode = KEYCODE_F5
        case .keyboardF6:
            keyCode = KEYCODE_F6
        case .keyboardF7:
            keyCode = KEYCODE_F7
        case .keyboardF8:
            keyCode = KEYCODE_F8
        case .keyboardF9:
            keyCode = KEYCODE_F9
        case .keyboardF10:
            keyCode = KEYCODE_F10
        case .keyboardF11:
            keyCode = KEYCODE_F11
        case .keyboardF12:
            keyCode = KEYCODE_F12
        default:
            return nil
        }
        return (keyCode: keyCode, metaState: metaState(from: modifiers))
    }
}
