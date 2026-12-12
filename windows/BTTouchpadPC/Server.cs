using System;
using System.IO;
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Threading;
using System.Windows.Forms;

namespace BTTouchpadPC
{
    /// <summary>
    /// Waits for the phone in the local network.
    ///  - UDP 47800: answers "BTTP?" with "BTTP! &lt;id&gt; &lt;tcpPort&gt; &lt;pc name&gt;" (automatic discovery).
    ///  - TCP 47801: one phone at a time sends text commands, one per line.
    /// The first time a phone connects, Windows asks whether to allow it.
    /// </summary>
    internal sealed class Server
    {
        public const int UdpPort = 47800;
        public const int TcpPort = 47801;

        /// <summary>Status text for the tray icon; raised from background threads.</summary>
        public event Action<string> StatusChanged;
        /// <summary>A phone connected (name) – for the small notification.</summary>
        public event Action<string> PhoneConnected;

        public volatile bool Paused;
        public string ConnectedPhone { get; private set; }

        private readonly string pcId = Settings.PcId;
        private readonly string pcName = Environment.MachineName;
        private TcpListener tcp;
        private UdpClient udp;
        private volatile TcpClient current;
        private readonly object clientLock = new object();
        private volatile bool running;

        public void Start()
        {
            running = true;
            new Thread(UdpLoop) { IsBackground = true, Name = "discovery" }.Start();
            new Thread(TcpLoop) { IsBackground = true, Name = "listener" }.Start();
            Status("Waiting for the phone");
        }

        public void Stop()
        {
            running = false;
            try { udp?.Close(); } catch { }
            try { tcp?.Stop(); } catch { }
            DropCurrent();
        }

        private void Status(string s) => StatusChanged?.Invoke(s);

        // ---------------- discovery ----------------

        private void UdpLoop()
        {
            while (running)
            {
                try
                {
                    udp = new UdpClient(AddressFamily.InterNetwork);
                    udp.Client.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
                    udp.Client.Bind(new IPEndPoint(IPAddress.Any, UdpPort));
                    while (running)
                    {
                        var from = new IPEndPoint(IPAddress.Any, 0);
                        var data = udp.Receive(ref from);
                        var msg = Encoding.UTF8.GetString(data).Trim();
                        if (msg.StartsWith("U "))
                        {
                            // mouse movement over UDP: only from the phone that is connected over TCP
                            HandleUdpMotion(msg, from);
                            continue;
                        }
                        if (msg != "BTTP?") continue;
                        var answer = Encoding.UTF8.GetBytes("BTTP! " + pcId + " " + TcpPort + " " + pcName);
                        udp.Send(answer, answer.Length, from);
                    }
                }
                catch (Exception e)
                {
                    if (!running) return;
                    Status("Discovery problem: " + e.Message);
                    try { udp?.Close(); } catch { }
                    Thread.Sleep(3000);
                }
            }
        }

        // ---------------- connections ----------------

        private void TcpLoop()
        {
            while (running)
            {
                try
                {
                    tcp = new TcpListener(IPAddress.Any, TcpPort);
                    tcp.Start();
                    while (running)
                    {
                        var c = tcp.AcceptTcpClient();
                        new Thread(() => Handle(c)) { IsBackground = true, Name = "phone" }.Start();
                    }
                }
                catch (Exception e)
                {
                    if (!running) return;
                    Status("Cannot listen on port " + TcpPort + ": " + e.Message);
                    try { tcp?.Stop(); } catch { }
                    Thread.Sleep(3000);
                }
            }
        }

        private void DropCurrent()
        {
            lock (clientLock)
            {
                try { current?.Close(); } catch { }
                current = null;
            }
        }

        private void Handle(TcpClient client)
        {
            string phoneName = "phone";
            bool isCurrent = false;
            try
            {
                client.NoDelay = true;
                var stream = client.GetStream();
                var reader = new StreamReader(stream, new UTF8Encoding(false));
                var writer = new StreamWriter(stream, new UTF8Encoding(false)) { AutoFlush = true, NewLine = "\n" };

                client.ReceiveTimeout = 10000;
                var hello = reader.ReadLine();
                if (hello == null || !hello.StartsWith("HELLO ")) { client.Close(); return; }
                var parts = hello.Split(new[] { ' ' }, 3);
                var phoneId = parts.Length > 1 ? parts[1] : "";
                phoneName = parts.Length > 2 ? parts[2] : "phone";

                if (!Settings.IsAllowed(phoneId))
                {
                    Status("Asking whether to allow " + phoneName + "…");
                    var answer = MessageBox.Show(
                        "Allow the phone \"" + phoneName + "\" to control the mouse and keyboard of this computer?\n\n" +
                        "Choose Yes only if it is your phone. You will not be asked again for it.",
                        "BT Touchpad PC",
                        MessageBoxButtons.YesNo, MessageBoxIcon.Question, MessageBoxDefaultButton.Button2,
                        MessageBoxOptions.DefaultDesktopOnly);
                    if (answer != DialogResult.Yes)
                    {
                        try { writer.WriteLine("DENIED"); } catch { }
                        client.Close();
                        Status(ConnectedPhone != null ? "Connected: " + ConnectedPhone : "Waiting for the phone");
                        return;
                    }
                    Settings.Allow(phoneId, phoneName);
                }

                // only one phone at a time: the new one replaces the old one
                lock (clientLock)
                {
                    try { current?.Close(); } catch { }
                    current = client;
                }
                isCurrent = true;
                Input.ReleaseAll();
                writer.WriteLine("OK " + pcName + "|udp");
                ConnectedPhone = phoneName;
                Status("Connected: " + phoneName);
                PhoneConnected?.Invoke(phoneName);

                // the phone sends "P" every 3 s; if nothing comes for 12 s, it is gone
                client.ReceiveTimeout = 12000;
                string line;
                while ((line = reader.ReadLine()) != null)
                {
                    if (line == "BYE") break;
                    if (!Paused) Execute(line);
                }
            }
            catch
            {
                // timeout or broken connection: just end this phone's session
            }
            finally
            {
                try { client.Close(); } catch { }
                if (isCurrent)
                {
                    bool stillCurrent;
                    lock (clientLock)
                    {
                        stillCurrent = current == client;
                        if (stillCurrent) current = null;
                    }
                    if (stillCurrent)
                    {
                        Input.ReleaseAll();
                        ConnectedPhone = null;
                        Status("Waiting for the phone");
                    }
                }
            }
        }

        /// <summary>"U M dx dy W n" – movement and wheel; lost packets are simply skipped.</summary>
        private void HandleUdpMotion(string msg, IPEndPoint from)
        {
            try
            {
                var c = current;
                if (c == null || Paused) return;
                var remote = c.Client.RemoteEndPoint as IPEndPoint;
                if (remote == null || !remote.Address.Equals(from.Address)) return;
                var a = msg.Split(' ');
                for (int i = 1; i < a.Length; i++)
                {
                    if (a[i] == "M" && i + 2 < a.Length) { Input.Move(int.Parse(a[i + 1]), int.Parse(a[i + 2])); i += 2; }
                    else if (a[i] == "W" && i + 1 < a.Length) { Input.Wheel(int.Parse(a[i + 1])); i += 1; }
                }
            }
            catch
            {
                // malformed packet: ignore
            }
        }

        /// <summary>
        /// M dx dy | W n | H n | B mask | K usage mod | T text | D mediaBit | P (ping)
        /// </summary>
        private static void Execute(string line)
        {
            if (line.Length == 0) return;
            try
            {
                char cmd = line[0];
                if (cmd == 'T')
                {
                    if (line.Length > 2) Input.Type(line.Substring(2));
                    return;
                }
                var a = line.Split(' ');
                switch (cmd)
                {
                    case 'M': Input.Move(int.Parse(a[1]), int.Parse(a[2])); break;
                    case 'W': Input.Wheel(int.Parse(a[1])); break;
                    case 'H': Input.HWheel(int.Parse(a[1])); break;
                    case 'B': Input.SetButtons(int.Parse(a[1])); break;
                    case 'K': Input.HidKey(int.Parse(a[1]), a.Length > 2 ? int.Parse(a[2]) : 0); break;
                    case 'D': Input.Media(int.Parse(a[1])); break;
                    // 'P' = ping, nothing to do
                }
            }
            catch
            {
                // a malformed line is ignored
            }
        }
    }
}
