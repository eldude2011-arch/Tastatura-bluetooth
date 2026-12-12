using System;
using System.Runtime.InteropServices;

namespace BTTouchpadPC
{
    /// <summary>Moves the mouse and presses keys through Windows SendInput.</summary>
    internal static class Input
    {
        private const uint INPUT_MOUSE = 0;
        private const uint INPUT_KEYBOARD = 1;

        private const uint MOUSEEVENTF_MOVE = 0x0001;
        private const uint MOUSEEVENTF_LEFTDOWN = 0x0002;
        private const uint MOUSEEVENTF_LEFTUP = 0x0004;
        private const uint MOUSEEVENTF_RIGHTDOWN = 0x0008;
        private const uint MOUSEEVENTF_RIGHTUP = 0x0010;
        private const uint MOUSEEVENTF_MIDDLEDOWN = 0x0020;
        private const uint MOUSEEVENTF_MIDDLEUP = 0x0040;
        private const uint MOUSEEVENTF_WHEEL = 0x0800;
        private const uint MOUSEEVENTF_HWHEEL = 0x1000;

        private const uint KEYEVENTF_EXTENDEDKEY = 0x0001;
        private const uint KEYEVENTF_KEYUP = 0x0002;
        private const uint KEYEVENTF_UNICODE = 0x0004;

        private const int WHEEL_DELTA = 120;

        [StructLayout(LayoutKind.Sequential)]
        private struct MOUSEINPUT
        {
            public int dx;
            public int dy;
            public uint mouseData;
            public uint dwFlags;
            public uint time;
            public IntPtr dwExtraInfo;
        }

        [StructLayout(LayoutKind.Sequential)]
        private struct KEYBDINPUT
        {
            public ushort wVk;
            public ushort wScan;
            public uint dwFlags;
            public uint time;
            public IntPtr dwExtraInfo;
        }

        [StructLayout(LayoutKind.Sequential)]
        private struct HARDWAREINPUT
        {
            public uint uMsg;
            public ushort wParamL;
            public ushort wParamH;
        }

        [StructLayout(LayoutKind.Explicit)]
        private struct InputUnion
        {
            [FieldOffset(0)] public MOUSEINPUT mi;
            [FieldOffset(0)] public KEYBDINPUT ki;
            [FieldOffset(0)] public HARDWAREINPUT hi;
        }

        [StructLayout(LayoutKind.Sequential)]
        private struct INPUT
        {
            public uint type;
            public InputUnion U;
        }

        [DllImport("user32.dll", SetLastError = true)]
        private static extern uint SendInput(uint nInputs, INPUT[] pInputs, int cbSize);

        private static void Send(params INPUT[] inputs)
        {
            if (inputs.Length > 0) SendInput((uint)inputs.Length, inputs, Marshal.SizeOf(typeof(INPUT)));
        }

        private static INPUT Mouse(uint flags, int dx = 0, int dy = 0, int data = 0)
        {
            var i = new INPUT { type = INPUT_MOUSE };
            i.U.mi = new MOUSEINPUT { dx = dx, dy = dy, mouseData = unchecked((uint)data), dwFlags = flags };
            return i;
        }

        private static INPUT Key(ushort vk, bool up, bool extended = false)
        {
            var i = new INPUT { type = INPUT_KEYBOARD };
            uint flags = 0;
            if (up) flags |= KEYEVENTF_KEYUP;
            if (extended) flags |= KEYEVENTF_EXTENDEDKEY;
            i.U.ki = new KEYBDINPUT { wVk = vk, dwFlags = flags };
            return i;
        }

        private static INPUT Unicode(char c, bool up)
        {
            var i = new INPUT { type = INPUT_KEYBOARD };
            i.U.ki = new KEYBDINPUT { wScan = c, dwFlags = KEYEVENTF_UNICODE | (up ? KEYEVENTF_KEYUP : 0) };
            return i;
        }

        // ---------------- mouse ----------------

        public static void Move(int dx, int dy) => Send(Mouse(MOUSEEVENTF_MOVE, dx, dy));

        /// <summary>steps > 0 = scroll up (same as the HID wheel).</summary>
        public static void Wheel(int steps) => Send(Mouse(MOUSEEVENTF_WHEEL, data: steps * WHEEL_DELTA));

        /// <summary>
        /// Horizontal scroll. From the phone, steps > 0 means the finger moved right,
        /// and the content follows the finger, so the view scrolls left.
        /// </summary>
        public static void HWheel(int steps) => Send(Mouse(MOUSEEVENTF_HWHEEL, data: -steps * WHEEL_DELTA));

        private static int buttons;

        /// <summary>Bit 1 = left, 2 = right, 4 = middle. Sends only what changed.</summary>
        public static void SetButtons(int mask)
        {
            int changed = mask ^ buttons;
            buttons = mask;
            if ((changed & 1) != 0) Send(Mouse((mask & 1) != 0 ? MOUSEEVENTF_LEFTDOWN : MOUSEEVENTF_LEFTUP));
            if ((changed & 2) != 0) Send(Mouse((mask & 2) != 0 ? MOUSEEVENTF_RIGHTDOWN : MOUSEEVENTF_RIGHTUP));
            if ((changed & 4) != 0) Send(Mouse((mask & 4) != 0 ? MOUSEEVENTF_MIDDLEDOWN : MOUSEEVENTF_MIDDLEUP));
        }

        /// <summary>Releases everything (when the phone disconnects in the middle of a drag).</summary>
        public static void ReleaseAll() => SetButtons(0);

        // ---------------- keyboard ----------------

        /// <summary>Types text as real characters, so diacritics work too.</summary>
        public static void Type(string text)
        {
            foreach (char c in text)
            {
                if (c == '\n') { PressVk(0x0D); continue; }
                if (c == '\t') { PressVk(0x09); continue; }
                Send(Unicode(c, false), Unicode(c, true));
            }
        }

        /// <summary>A key given as HID usage code (what the phone sends over Bluetooth too) + modifiers.</summary>
        public static void HidKey(int usage, int mod)
        {
            ushort vk = HidToVk(usage);
            if (vk == 0) return;
            var list = new System.Collections.Generic.List<INPUT>();
            ushort[] mods = { 0x11, 0x10, 0x12, 0x5B };     // Ctrl, Shift, Alt, Win
            for (int b = 0; b < 4; b++) if ((mod & (1 << b)) != 0 || (mod & (16 << b)) != 0) list.Add(Key(mods[b], false));
            bool ext = IsExtended(vk);
            list.Add(Key(vk, false, ext));
            list.Add(Key(vk, true, ext));
            for (int b = 3; b >= 0; b--) if ((mod & (1 << b)) != 0 || (mod & (16 << b)) != 0) list.Add(Key(mods[b], true));
            Send(list.ToArray());
        }

        private static void PressVk(ushort vk)
        {
            bool ext = IsExtended(vk);
            Send(Key(vk, false, ext), Key(vk, true, ext));
        }

        /// <summary>Media keys; same bit numbers as the phone's Bluetooth media report.</summary>
        public static void Media(int bit)
        {
            ushort vk;
            switch (bit)
            {
                case 0: vk = 0xAF; break;   // volume up
                case 1: vk = 0xAE; break;   // volume down
                case 2: vk = 0xAD; break;   // mute
                case 3: vk = 0xB3; break;   // play / pause
                case 4: vk = 0xB0; break;   // next track
                case 5: vk = 0xB1; break;   // previous track
                default: return;
            }
            Send(Key(vk, false, true), Key(vk, true, true));
        }

        private static bool IsExtended(ushort vk) =>
            (vk >= 0x21 && vk <= 0x28) || vk == 0x2D || vk == 0x2E || (vk >= 0xA6 && vk <= 0xB7);

        private static ushort HidToVk(int u)
        {
            if (u >= 0x04 && u <= 0x1D) return (ushort)('A' + (u - 0x04));    // letters
            if (u >= 0x1E && u <= 0x26) return (ushort)('1' + (u - 0x1E));    // 1..9
            switch (u)
            {
                case 0x27: return (ushort)'0';
                case 0x28: return 0x0D;   // Enter
                case 0x29: return 0x1B;   // Esc
                case 0x2A: return 0x08;   // Backspace
                case 0x2B: return 0x09;   // Tab
                case 0x2C: return 0x20;   // Space
                case 0x4A: return 0x24;   // Home
                case 0x4B: return 0x21;   // Page Up
                case 0x4C: return 0x2E;   // Delete
                case 0x4D: return 0x23;   // End
                case 0x4E: return 0x22;   // Page Down
                case 0x4F: return 0x27;   // Right
                case 0x50: return 0x25;   // Left
                case 0x51: return 0x28;   // Down
                case 0x52: return 0x26;   // Up
            }
            if (u >= 0x3A && u <= 0x45) return (ushort)(0x70 + (u - 0x3A));  // F1..F12
            return 0;
        }
    }
}
