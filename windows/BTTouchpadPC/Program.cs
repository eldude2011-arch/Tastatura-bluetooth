using System;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Threading;
using System.Windows.Forms;

namespace BTTouchpadPC
{
    /// <summary>
    /// BT Touchpad PC: lets the BT Touchpad phone app control this computer over Wi-Fi.
    /// No window: it lives as an icon next to the clock, with a small menu.
    /// </summary>
    internal static class Program
    {
        [STAThread]
        private static void Main()
        {
            // only one copy at a time
            using (var mutex = new Mutex(true, "BTTouchpadPC_single_instance", out bool first))
            {
                if (!first) return;
                Application.EnableVisualStyles();
                Application.SetCompatibleTextRenderingDefault(false);
                Application.Run(new TrayApp());
            }
        }
    }

    internal sealed class TrayApp : ApplicationContext
    {
        private readonly NotifyIcon icon;
        private readonly Server server = new Server();
        private readonly ToolStripMenuItem statusItem;
        private readonly ToolStripMenuItem pauseItem;
        private readonly ToolStripMenuItem startupItem;
        private readonly ToolStripMenuItem forgetItem;
        private readonly Control ui = new Control();     // to come back to the UI thread
        private string status = "Starting…";

        public TrayApp()
        {
            var _ = ui.Handle;      // creates the hidden window that BeginInvoke needs
            if (Settings.FirstRun) Settings.StartWithWindows = true;

            statusItem = new ToolStripMenuItem(status) { Enabled = false };
            pauseItem = new ToolStripMenuItem("Pause", null, (s, e) => TogglePause());
            startupItem = new ToolStripMenuItem("Start with Windows", null, (s, e) =>
            {
                Settings.StartWithWindows = !Settings.StartWithWindows;
                startupItem.Checked = Settings.StartWithWindows;
            }) { Checked = Settings.StartWithWindows };
            forgetItem = new ToolStripMenuItem("Forget allowed phones", null, (s, e) =>
            {
                Settings.ForgetPhones();
                icon.ShowBalloonTip(3000, "BT Touchpad PC", "Phones forgotten. Next time each phone will be asked again.", ToolTipIcon.Info);
            });

            var menu = new ContextMenuStrip();
            menu.Items.Add(new ToolStripMenuItem("BT Touchpad PC " + Application.ProductVersion) { Enabled = false });
            menu.Items.Add(statusItem);
            menu.Items.Add(new ToolStripSeparator());
            menu.Items.Add(pauseItem);
            menu.Items.Add(startupItem);
            menu.Items.Add(forgetItem);
            menu.Items.Add(new ToolStripSeparator());
            menu.Items.Add(new ToolStripMenuItem("Exit", null, (s, e) => Exit()));
            menu.Opening += (s, e) =>
            {
                startupItem.Checked = Settings.StartWithWindows;
                forgetItem.Enabled = Settings.AllowedCount > 0;
            };

            icon = new NotifyIcon
            {
                Icon = MakeIcon(),
                Text = "BT Touchpad PC",
                ContextMenuStrip = menu,
                Visible = true
            };

            server.StatusChanged += s => OnUi(() => SetStatus(s));
            server.PhoneConnected += name => OnUi(() =>
                icon.ShowBalloonTip(2000, "BT Touchpad PC", name + " connected", ToolTipIcon.Info));
            server.Start();
        }

        private void OnUi(Action a)
        {
            try
            {
                if (ui.InvokeRequired) ui.BeginInvoke(a); else a();
            }
            catch { }
        }

        private void SetStatus(string s)
        {
            status = s;
            var shown = server.Paused ? "Paused" : s;
            statusItem.Text = shown;
            var tip = "BT Touchpad PC – " + shown;
            icon.Text = tip.Length > 63 ? tip.Substring(0, 63) : tip;   // Windows limit
        }

        private void TogglePause()
        {
            server.Paused = !server.Paused;
            pauseItem.Checked = server.Paused;
            SetStatus(status);
        }

        private void Exit()
        {
            server.Stop();
            icon.Visible = false;
            icon.Dispose();
            ExitThread();
        }

        /// <summary>A small touchpad drawing, made in code so no icon file is needed.</summary>
        private static Icon MakeIcon()
        {
            var bmp = new Bitmap(32, 32);
            using (var g = Graphics.FromImage(bmp))
            {
                g.SmoothingMode = SmoothingMode.AntiAlias;
                g.Clear(Color.Transparent);
                using (var path = Rounded(new Rectangle(3, 5, 26, 22), 5))
                using (var fill = new SolidBrush(Color.FromArgb(70, 70, 70)))
                using (var pen = new Pen(Color.FromArgb(200, 200, 200), 2))
                {
                    g.FillPath(fill, path);
                    g.DrawPath(pen, path);
                }
                using (var pen = new Pen(Color.FromArgb(200, 200, 200), 2))
                    g.DrawLine(pen, 16, 19, 16, 26);                     // the two click buttons
                using (var dot = new SolidBrush(Color.FromArgb(80, 160, 255)))
                    g.FillEllipse(dot, 20, 8, 6, 6);                        // "wireless" dot
            }
            return Icon.FromHandle(bmp.GetHicon());
        }

        private static GraphicsPath Rounded(Rectangle r, int radius)
        {
            var p = new GraphicsPath();
            int d = radius * 2;
            p.AddArc(r.X, r.Y, d, d, 180, 90);
            p.AddArc(r.Right - d, r.Y, d, d, 270, 90);
            p.AddArc(r.Right - d, r.Bottom - d, d, d, 0, 90);
            p.AddArc(r.X, r.Bottom - d, d, d, 90, 90);
            p.CloseFigure();
            return p;
        }
    }
}
