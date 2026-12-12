using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using Microsoft.Win32;

namespace BTTouchpadPC
{
    /// <summary>Small settings kept in %APPDATA%\BTTouchpadPC and the "start with Windows" registry entry.</summary>
    internal static class Settings
    {
        private static readonly string Dir =
            Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "BTTouchpadPC");
        private static readonly string AllowedFile = Path.Combine(Dir, "allowed-phones.txt");
        private static readonly string IdFile = Path.Combine(Dir, "pc-id.txt");
        private const string RunKey = @"Software\Microsoft\Windows\CurrentVersion\Run";
        private const string RunName = "BTTouchpadPC";
        private static readonly object Lock = new object();

        /// <summary>A fixed id for this PC, so the phone recognises it even if its address changes.</summary>
        public static string PcId
        {
            get
            {
                lock (Lock)
                {
                    try
                    {
                        if (File.Exists(IdFile))
                        {
                            var id = File.ReadAllText(IdFile).Trim();
                            if (id.Length > 0) return id;
                        }
                        Directory.CreateDirectory(Dir);
                        var fresh = Guid.NewGuid().ToString("N").Substring(0, 16);
                        File.WriteAllText(IdFile, fresh);
                        return fresh;
                    }
                    catch
                    {
                        return Environment.MachineName.ToLowerInvariant();
                    }
                }
            }
        }

        /// <summary>Phones you said "Yes" to; line format: id|name</summary>
        private static Dictionary<string, string> LoadAllowed()
        {
            var d = new Dictionary<string, string>();
            try
            {
                if (!File.Exists(AllowedFile)) return d;
                foreach (var line in File.ReadAllLines(AllowedFile))
                {
                    var p = line.Split(new[] { '|' }, 2);
                    if (p[0].Length > 0) d[p[0]] = p.Length > 1 ? p[1] : "";
                }
            }
            catch { }
            return d;
        }

        public static bool IsAllowed(string phoneId)
        {
            lock (Lock) return LoadAllowed().ContainsKey(phoneId);
        }

        public static void Allow(string phoneId, string name)
        {
            lock (Lock)
            {
                var d = LoadAllowed();
                d[phoneId] = name.Replace("\n", " ").Replace("|", " ");
                try
                {
                    Directory.CreateDirectory(Dir);
                    File.WriteAllLines(AllowedFile, d.Select(kv => kv.Key + "|" + kv.Value));
                }
                catch { }
            }
        }

        public static int AllowedCount
        {
            get { lock (Lock) return LoadAllowed().Count; }
        }

        public static void ForgetPhones()
        {
            lock (Lock)
            {
                try { if (File.Exists(AllowedFile)) File.Delete(AllowedFile); } catch { }
            }
        }

        public static bool StartWithWindows
        {
            get
            {
                try
                {
                    using (var k = Registry.CurrentUser.OpenSubKey(RunKey))
                        return k?.GetValue(RunName) != null;
                }
                catch { return false; }
            }
            set
            {
                try
                {
                    using (var k = Registry.CurrentUser.CreateSubKey(RunKey))
                    {
                        if (value) k.SetValue(RunName, "\"" + System.Windows.Forms.Application.ExecutablePath + "\"");
                        else k.DeleteValue(RunName, false);
                    }
                }
                catch { }
            }
        }

        /// <summary>The first time the program runs, it turns "start with Windows" on.</summary>
        public static bool FirstRun
        {
            get
            {
                var marker = Path.Combine(Dir, "first-run-done");
                if (File.Exists(marker)) return false;
                try { Directory.CreateDirectory(Dir); File.WriteAllText(marker, DateTime.Now.ToString("s")); } catch { }
                return true;
            }
        }
    }
}
