# Testy odbiornika - uruchamiane w Windows PowerShell 5.1 (tak jak u uzytkownika).
# Excel jest zastapiony atrapa (obiekty PowerShell z tym samym modelem: ActiveSheet, ActiveCell, Range, Value2...).
$ErrorActionPreference = "Stop"
$env:SKANER_NOLOOP = "1"
$global:Pass = 0
$global:Fail = 0
# SKANER_FAST=1: atrapa Excela ma makra skoroszytu v20 (TelefonStan/Wybierz/Tryb/Ilosc) i odbiornik uzywa szybkiej sciezki.
# Bez tej zmiennej atrapa udaje stary plik (bez tych makr) i odbiornik dziala starą sciezka - te same scenariusze dzialaja w obu trybach.
$global:FastMode = ($env:SKANER_FAST -eq "1")

function global:Check($name, $actual, $expected) {
    if ($actual -ceq $expected) {
        $global:Pass++
        Write-Output ("PASS  " + $name)
    } else {
        $global:Fail++
        Write-Output ("FAIL  " + $name)
        Write-Output ("      oczekiwano: [" + $expected + "]")
        Write-Output ("      jest:       [" + $actual + "]")
    }
}

$recv = Join-Path $PSScriptRoot "..\odbiornik\odbiornik.ps1"

# --- 0. skladnia ---
$tokens = $null; $errs = $null
[void][System.Management.Automation.Language.Parser]::ParseFile((Resolve-Path $recv).Path, [ref]$tokens, [ref]$errs)
Check "skladnia odbiornik.ps1 (bledy parsera)" $errs.Count 0
if ($errs.Count -gt 0) { $errs | ForEach-Object { Write-Output ("      " + $_.Message + " @ linia " + $_.Extent.StartLineNumber) } }

. $recv
$BusyWaitMs = 0       # w testach odbiornik nie czeka na zajety Excel (osobne testy ponawiania ustawiaja to jawnie)
$PoZapisieMs = 300

# --- atrapa Excela: PRAWDZIWE obiekty .NET (a nie PowerShellowe), bo odbiornik czyta je przez InvokeMember,
# tak samo jak prawdziwy Excel (COM). Zajety Excel = wlasciwosci i metody rzucaja COMException z kodem HRESULT.
Add-Type @"
using System;
using System.Collections;
using System.Globalization;
using System.Runtime.InteropServices;

public class FakeState {
    public string ActiveSheetName = "Skanowanie";
    public int Row = 3;
    public int Col = 2;
    public long Hwnd = 0;
    public bool RefuseQty = false;
    public bool RefuseSelect = false;
    public bool RefuseAdd = false;
    public bool MacroMissing = false;   // Application.Run nie znajduje zadnego makra (makra wylaczone)
    public bool TelefonMissing = false; // brak modulu KOD 7 (makra Telefon*)
    public int BusyHr = 0;            // != 0: kazde wywolanie zglasza ten blad (Excel zajety)
    public bool BusyOnBaza = false;   // zajety dopiero przy odczycie zakresu Bazy
    public bool BusyOnSetC3 = false;  // zajety dopiero przy wpisywaniu ilosci
    public bool BusyOnRun = false;    // zajety dopiero przy uruchamianiu makra
    public int BusyCode = -2147418111;
    public int BusyTimes = 0;         // pierwsze N wywolan zglasza "Excel zajety", potem dziala normalnie (np. Excel zapisuje plik)
    public int BusyAfterQty = 0;      // po wykonaniu makra ilosci: nastepnych N wywolan zglasza "Excel zajety"
    public bool Saved = true;         // czy skoroszyt jest zapisany (Workbook.Saved)
    public string FullName = "";      // sciezka pliku (do odczytu godziny ostatniego zapisu)
    public int SaveCalls = 0;         // ile razy wywolano makro TelefonZapisz
    public bool SaveFails = false;    // TelefonZapisz zglasza blad
    public int CellsRead = 0;         // ile komorek Bazy odczytano (odbiornik ma czytac tylko to, co potrzebne)
    public int Checks = 0;            // ile wywolan Excela wykonano (do sprawdzenia, ze PING nie czeka)
    public Hashtable Cells = new Hashtable();
    public Array Baza = Array.CreateInstance(typeof(object), new int[] { 3000, 11 }, new int[] { 1, 1 });
    public string LastOp = null;
    public int LastRow = 0;
    public double LastQty = 0;
    public double LastBefore = 0;
    public int RunCount = 0;
    public int BazaWrites = 0;
    public int AutoSaves = 0;
    public string LastRun = null;
    public int MacroVersion = 2;      // wartosc zwracana przez TelefonWersja (2 = makra z zerowaniem stanow)
    public bool ZeroFails = false;    // TelefonZeruj zglasza blad (np. nie udala sie kopia zapasowa)
    public int ZeroCalls = 0;
    public bool FastMacros = false;     // skoroszyt v20: makra TelefonStan/TelefonWybierz/TelefonTryb/TelefonIlosc
    public bool FastOtherWb = false;    // w Excelu aktywny jest inny skoroszyt (makra odpowiadaja OTHERWB / aktywny=0)
    public int FastThrow = 0;           // != 0: szybkie makro konczy sie tym bledem COM (zamiast odpowiedzi)
    public bool FastThrowAfter = false; // blad dopiero PO wykonaniu operacji (np. zerwane polaczenie po wpisaniu ilosci)

    public void Check() {
        Checks++;
        if (BusyHr != 0) throw new COMException("Call was rejected by callee", BusyHr);
        if (BusyTimes > 0) { BusyTimes--; throw new COMException("Call was rejected by callee", BusyCode); }
    }

    public string CodeOf(int r) {
        object k = Baza.GetValue(r, 3);
        if (k == null) return "";
        return (k is double) ? ((double)k).ToString("0", CultureInfo.InvariantCulture) : Convert.ToString(k, CultureInfo.InvariantCulture);
    }

    // skoroszyt v22: kolumna K "Kody dodatkowe" (kody po sredniku) - makra v22 (TelefonWersja >= 3) szukaja takze w niej
    public bool HasK() { return (Baza.GetValue(1, 11) as string) == "Kody dodatkowe"; }
    public int AliasRow(string code) {
        if (!HasK() || MacroVersion < 3 || code == null || code == "") return 0;
        for (int r = 2; r <= 3000; r++) {
            string k = Baza.GetValue(r, 11) as string;
            if (k == null) continue;
            foreach (string t in k.Split(';')) { if (t.Trim() == code) return r; }
        }
        return 0;
    }

    // jak makro: kod z bazy albo tekst konczacy sie na "(#wiersz)"
    public int ResolveRow(string text) {
        if (text == null) return 0;
        text = text.Trim();
        if (text == "") return 0;
        int i = text.LastIndexOf("(#");
        if (i >= 0 && text.EndsWith(")")) {
            int n;
            if (int.TryParse(text.Substring(i + 2, text.Length - i - 3), out n) && n >= 2 && n <= 3000 && Baza.GetValue(n, 2) != null) return n;
            return 0;
        }
        for (int r = 2; r <= 3000; r++) {
            if (CodeOf(r) == text) return r;
        }
        return AliasRow(text);
    }

    public void OnB3(string sheet, object value) {
        string s = value as string;
        if (s == null || s.Trim() == "") return;
        if (RefuseSelect) return;
        if (ResolveRow(s) > 0) { Row = 3; Col = 3; }
    }

    public void Macro(string sheet, object qtyObj) {
        if (RefuseQty) return;
        double qty = Convert.ToDouble(qtyObj, CultureInfo.InvariantCulture);
        string code = Convert.ToString(Cells[sheet + "!B3"], CultureInfo.InvariantCulture);
        int found = ResolveRow(code);
        if (found == 0) return;
        double stan = Convert.ToDouble(Baza.GetValue(found, 4), CultureInfo.InvariantCulture);
        double nowy; string verb;
        if (sheet == "Usuwanie") { nowy = stan - qty; verb = "Usunieto"; } else { nowy = stan + qty; verb = "Dodano"; }
        Baza.SetValue((object)nowy, found, 4);
        Cells[sheet + "!B18"] = verb + " " + qty.ToString("0.###", CultureInfo.InvariantCulture) + " szt. do: " + Convert.ToString(Baza.GetValue(found, 2)) +
            " (bylo " + stan.ToString("0.###", CultureInfo.InvariantCulture) + ", jest " + nowy.ToString("0.###", CultureInfo.InvariantCulture) + ")";
        Cells[sheet + "!B3"] = null;
        Cells[sheet + "!C3"] = null;
        Row = 3; Col = 2;
        LastOp = (sheet == "Usuwanie") ? "USUNIETO" : "DODANO";
        LastRow = found; LastQty = qty; LastBefore = stan;
        BusyTimes = BusyAfterQty;
        Saved = false;
    }

    static string Cl(object o) {
        string s = Convert.ToString(o, CultureInfo.InvariantCulture);
        if (s == null) return "";
        return s.Replace('\t', ' ').Replace('\r', ' ').Replace('\n', ' ').Replace('|', ' ').Replace('\u0001', ' ').Trim();
    }

    // wiersz Bazy A:J jak w makrze WierszTekst: pola poprzedzone znakiem o kodzie 1 (puste, "n"+liczba, "s"+tekst)
    string Dump(int r) {
        System.Text.StringBuilder sb = new System.Text.StringBuilder();
        for (int c = 1; c <= 10; c++) {
            object x = Baza.GetValue(r, c);
            string t;
            if (x == null) t = "";
            else if (x is double) t = "n" + ((double)x).ToString("R", CultureInfo.InvariantCulture);
            else if (x is string) t = "s" + ((string)x).Replace('\u0001', ' ');
            else t = "s" + Convert.ToString(x, CultureInfo.InvariantCulture);
            sb.Append('\u0001').Append(t);
        }
        return sb.ToString();
    }

    public static bool IsFastName(string n) {
        return n == "TelefonStan" || n == "TelefonWybierz" || n == "TelefonTryb" || n == "TelefonIlosc";
    }

    // makra v20 - to samo, co robi VBA (Module1: TelefonStan, TelefonWybierz, TelefonTryb, TelefonIlosc)
    public object RunMacroArgs(string name, object[] a) {
        if (!FastMacros) throw new COMException("Cannot run the macro", -2146827284);
        if (FastThrow != 0 && !FastThrowAfter) throw new COMException("Server threw an exception", FastThrow);
        object res = FastImpl(name, a);
        if (FastThrow != 0 && FastThrowAfter) throw new COMException("Server threw an exception", FastThrow);
        return res;
    }

    bool IsScanSheet() { return ActiveSheetName == "Skanowanie" || ActiveSheetName == "Usuwanie"; }

    object FastImpl(string name, object[] a) {
        string sc = "\u0001";
        int ver = TelefonMissing ? 0 : MacroVersion;
        if (name == "TelefonStan") {
            string cands = (a.Length > 0 && a[0] != null) ? Convert.ToString(a[0], CultureInfo.InvariantCulture) : "";
            string zap = Saved ? "1" : "0";
            if (FastOtherWb) return string.Join(sc, new string[] { "OK", "0", "", "0", "0", Hwnd.ToString(), zap, FullName, ver.ToString(), "0" });
            if (BusyOnBaza && cands != "") throw new COMException("Call was rejected by callee", BusyCode);
            int zn = 0;
            if (cands != "") {
                string[] cs = cands.Split('|');
                for (int r = 2; r <= 3000; r++) {
                    string k = CodeOf(r).Trim();
                    if (k.Length > 0 && Array.IndexOf(cs, k) >= 0) { zn = r; break; }
                }
                if (zn == 0) { foreach (string c1 in cs) { int ar = AliasRow(c1); if (ar > 0) { zn = ar; break; } } }
            }
            string o = string.Join(sc, new string[] { "OK", "1", ActiveSheetName, Row.ToString(), Col.ToString(), Hwnd.ToString(), zap, FullName, ver.ToString(), zn.ToString() });
            if (zn > 0) o += Dump(zn);
            return o;
        }
        if (name == "TelefonWybierz") {
            int row = Convert.ToInt32(a[0], CultureInfo.InvariantCulture);
            string nazwa = (a.Length > 1 && a[1] != null) ? Convert.ToString(a[1], CultureInfo.InvariantCulture) : "";
            if (FastOtherWb) return "OTHERWB" + sc + "W Excelu aktywny jest inny skoroszyt.";
            if (IsScanSheet() && Row == 3 && Col == 3) return "BUSY" + sc + "WAITING";
            if (row < 2 || row > 3000) return "ERR" + sc + "Nieprawidłowy numer produktu.";
            object b = Baza.GetValue(row, 2);
            if (b == null || Convert.ToString(b, CultureInfo.InvariantCulture).Trim() == "") return "STALE" + sc + "Tego produktu nie ma już w Bazie. Odświeżam listę.";
            string nm = Cl(b);
            if (nazwa != "" && string.CompareOrdinal(nm, nazwa) != 0) return "STALE" + sc + "Produkt w bazie zmienił się w międzyczasie. Odświeżam listę.";
            if (!IsScanSheet()) return "ERR" + sc + "W Excelu aktywny jest arkusz '" + ActiveSheetName + "'. Wybierz tryb Dodawanie lub Usuwanie.";
            string txt = "(#" + row + ")";
            if (nm.Length > 0 && char.IsLetterOrDigit(nm[0])) txt = nm + " " + txt;
            string sh = ActiveSheetName;
            Cells[sh + "!B3"] = txt;
            OnB3(sh, txt);
            if (!(Row == 3 && Col == 3)) { Cells[sh + "!B3"] = null; return "ERR" + sc + "Excel nie przyjął produktu. Sprawdź komunikat na komputerze."; }
            return "OK" + sc + (sh == "Usuwanie" ? "REMOVE" : "ADD") + Dump(row);
        }
        if (name == "TelefonTryb") {
            string tryb = Convert.ToString(a[0], CultureInfo.InvariantCulture);
            if (tryb != "ADD" && tryb != "REMOVE" && tryb != "NEWPROD") return "ERR" + sc + "Nieznany tryb.";
            string cel = tryb == "REMOVE" ? "Usuwanie" : (tryb == "NEWPROD" ? "Nowy produkt" : "Skanowanie");
            foreach (string n in new string[] { "Skanowanie", "Usuwanie" }) { Cells[n + "!B3"] = null; Cells[n + "!C3"] = null; }
            ActiveSheetName = cel;
            Row = 3; Col = 2;
            return "OK" + sc + tryb;
        }
        if (name == "TelefonIlosc") {
            double q = Convert.ToDouble(a[0], CultureInfo.InvariantCulture);
            if (FastOtherWb) return "OTHERWB" + sc + "W Excelu aktywny jest inny skoroszyt.";
            if (!IsScanSheet()) return "ERR" + sc + "W Excelu aktywny jest arkusz '" + ActiveSheetName + "'. Przejdź do Skanowania lub Usuwania.";
            string sh = ActiveSheetName;
            string b3 = Convert.ToString(Cells[sh + "!B3"], CultureInfo.InvariantCulture);
            b3 = (b3 == null) ? "" : b3.Trim();
            if (b3 == "") return "ERR" + sc + "Najpierw zeskanuj kod produktu.";
            if (BusyOnSetC3) throw new COMException("Call was rejected by callee", BusyCode);
            Cells[sh + "!C3"] = q;
            Macro(sh, q);
            string po = Convert.ToString(Cells[sh + "!B3"], CultureInfo.InvariantCulture);
            if (po != null && po.Trim() != "") return "ERR" + sc + "Excel nie przyjął ilości. Sprawdź komunikat na komputerze.";
            return "OK" + sc + Cl(Cells[sh + "!B18"]) + sc + b3;
        }
        throw new COMException("Cannot run the macro", -2146827284);
    }

    public object RunMacro(string name) {
        if (name.StartsWith("Telefon") && TelefonMissing) throw new COMException("Cannot run the macro", -2146827284);
        if (name == "AutoZapis") { AutoSaves++; return null; }
        if (name == "TelefonWersja") return MacroVersion;
        if (name == "TelefonZapisz") {
            SaveCalls++;
            if (SaveFails) return "ERR|Zapis nie powiodl sie (plik tylko do odczytu).";
            Saved = true;
            return "OK|Zapisano o 12:34:56 (zapis trwal 0,1 s)";
        }
        if (name == "TelefonZeruj") {
            ZeroCalls++;
            if (ZeroFails) return "ERR|Nie udalo sie zapisac kopii zapasowej - stany NIE zostaly wyzerowane.";
            int n = 0;
            for (int r = 2; r <= 3000; r++) { object d = Baza.GetValue(r, 4); if (d != null) { n++; Baza.SetValue(null, r, 4); } }
            return "OK|Wyzerowano stany (" + n + " produktow). Kopia: C:\\kopie\\magazyn_przed_zerowaniem.xlsm";
        }
        if (name == "TelefonCofnijInfo") {
            if (LastOp == null) return "NONE|";
            return "OK|Cofnac: " + LastOp + " " + LastQty.ToString("0.###", CultureInfo.InvariantCulture) + " - " + Convert.ToString(Baza.GetValue(LastRow, 2));
        }
        if (name == "TelefonCofnij") {
            if (LastOp == null) return "ERR|Brak operacji do cofniecia.";
            string nm = Convert.ToString(Baza.GetValue(LastRow, 2));
            if (LastOp == "NOWY PRODUKT") {
                for (int c = 2; c <= 7; c++) Baza.SetValue(null, LastRow, c);
                Baza.SetValue(null, LastRow, 11);
            } else {
                Baza.SetValue((object)LastBefore, LastRow, 4);
            }
            string t = "Cofnieto: " + LastOp + " - " + nm;
            LastOp = null;
            return "OK|" + t;
        }
        if (name == "DodajNowyProdukt") {
            string code = Convert.ToString(Cells["Nowy produkt!B3"], CultureInfo.InvariantCulture);
            string nazwa = Convert.ToString(Cells["Nowy produkt!B4"], CultureInfo.InvariantCulture);
            if (code == null) code = "";
            if (RefuseAdd || nazwa == null || nazwa == "") return null;
            if (code != "" && ResolveRow(code) > 0) return null;
            int last = 1;
            for (int r = 2; r <= 3000; r++) { if (Baza.GetValue(r, 2) != null) last = r; }
            int nr = last + 1;
            Baza.SetValue(nazwa, nr, 2);
            if (code != "") Baza.SetValue(code, nr, 3);
            Baza.SetValue((object)Convert.ToDouble(Cells["Nowy produkt!B5"], CultureInfo.InvariantCulture), nr, 4);
            Baza.SetValue(Cells["Nowy produkt!B6"], nr, 5);
            Baza.SetValue((object)Convert.ToDouble(Cells["Nowy produkt!B7"], CultureInfo.InvariantCulture), nr, 6);
            Baza.SetValue((object)Convert.ToDouble(Cells["Nowy produkt!B8"], CultureInfo.InvariantCulture), nr, 7);
            for (int i = 3; i <= 8; i++) Cells["Nowy produkt!B" + i] = null;
            Cells["Nowy produkt!B12"] = "Dodano do bazy: " + nazwa + " (" + (code == "" ? "bez kodu" : code) + "), wiersz " + nr;
            ActiveSheetName = "Baza";
            LastOp = "NOWY PRODUKT"; LastRow = nr;
            return null;
        }
        throw new COMException("Cannot run the macro", -2146827284);
    }
}

public class FakeRange {
    private FakeState st; private string sheet; private string addr;
    public FakeRange(FakeState s, string sh, string a) { st = s; sheet = sh; addr = a; }
    public object Value2 {
        get {
            st.Check();
            if (sheet == "Baza" && addr.Contains(":")) {
                if (st.BusyOnBaza) throw new COMException("Call was rejected by callee", st.BusyCode);
                return ReadBaza();
            }
            return st.Cells[sheet + "!" + addr];
        }
        set {
            st.Check();
            if (st.BusyOnSetC3 && addr == "C3") throw new COMException("Call was rejected by callee", st.BusyCode);
            if (sheet == "Baza" && addr.Length >= 2 && ((addr[0] >= 'B' && addr[0] <= 'G') || addr[0] == 'K') && char.IsDigit(addr[1])) {
                st.Baza.SetValue(value, int.Parse(addr.Substring(1)), addr[0] - 'A' + 1);
                st.BazaWrites++;
                return;
            }
            st.Cells[sheet + "!" + addr] = value;
            if (addr == "C3") st.Macro(sheet, value);
            if (addr == "B3" && (sheet == "Skanowanie" || sheet == "Usuwanie")) st.OnB3(sheet, value);
        }
    }
    // Wycinek Bazy jak z Excela: tablica 2D indeksowana od 1 (pojedyncza komorka = sama wartosc)
    private object ReadBaza() {
        int i = addr.IndexOf(':');
        string a = addr.Substring(0, i), b = addr.Substring(i + 1);
        int c1 = a[0] - 'A' + 1, r1 = int.Parse(a.Substring(1));
        int c2 = b[0] - 'A' + 1, r2 = int.Parse(b.Substring(1));
        st.CellsRead += (r2 - r1 + 1) * (c2 - c1 + 1);
        if (r1 == r2 && c1 == c2) return st.Baza.GetValue(r1, c1);
        Array res = Array.CreateInstance(typeof(object), new int[] { r2 - r1 + 1, c2 - c1 + 1 }, new int[] { 1, 1 });
        for (int r = r1; r <= r2; r++) for (int c = c1; c <= c2; c++) res.SetValue(st.Baza.GetValue(r, c), r - r1 + 1, c - c1 + 1);
        return res;
    }
    public int Row { get { st.Check(); return st.Row; } }
    public int Column { get { st.Check(); return st.Col; } }
    public object ClearContents() {
        st.Check();
        if (addr.Contains(":")) {
            string[] p = addr.Split(':');
            int a = int.Parse(p[0].Substring(1));
            int b = int.Parse(p[1].Substring(1));
            for (int i = a; i <= b; i++) st.Cells[sheet + "!B" + i] = null;
        } else if (sheet == "Baza" && addr.Length >= 2 && ((addr[0] >= 'B' && addr[0] <= 'G') || addr[0] == 'K') && char.IsDigit(addr[1])) {
            st.Baza.SetValue(null, int.Parse(addr.Substring(1)), addr[0] - 'A' + 1);
            st.BazaWrites++;
        } else {
            st.Cells[sheet + "!" + addr] = null;
        }
        return true;
    }
    public object Select() { st.Check(); if (addr == "B3") { st.Row = 3; st.Col = 2; } return true; }
}

public class FakeSheet {
    private FakeState st; private string name;
    public FakeSheet(FakeState s, string n) { st = s; name = n; }
    public string Name { get { st.Check(); return name; } }
    public FakeRange Range(string addr) { st.Check(); return new FakeRange(st, name, addr); }
    public object Activate() { st.Check(); st.ActiveSheetName = name; return true; }
}

public class FakeSheets {
    private FakeState st;
    public FakeSheets(FakeState s) { st = s; }
    public FakeSheet Item(string n) {
        st.Check();
        if (n == "Baza" || n == "Skanowanie" || n == "Usuwanie" || n == "Historia" || n == "Nowy produkt") return new FakeSheet(st, n);
        throw new COMException("Subscript out of range", -2146827864);
    }
}

public class FakeWorkbook {
    private FakeState st;
    public FakeWorkbook(FakeState s) { st = s; }
    public string Name { get { st.Check(); return "magazyn.xlsm"; } }
    public bool Saved { get { st.Check(); return st.Saved; } }
    public string FullName { get { st.Check(); return st.FullName; } }
    public FakeSheets Worksheets { get { st.Check(); return new FakeSheets(st); } }
    public object Activate() { st.Check(); return true; }
}

public class FakeWorkbooks {
    private FakeState st;
    public FakeWorkbooks(FakeState s) { st = s; }
    public int Count { get { st.Check(); return 1; } }
    public FakeWorkbook Item(int i) { st.Check(); return new FakeWorkbook(st); }
}

public class FakeExcel {
    public FakeState State;
    public FakeExcel(FakeState s) { State = s; }
    public long Hwnd { get { State.Check(); return State.Hwnd; } }
    public FakeWorkbook ActiveWorkbook { get { State.Check(); return new FakeWorkbook(State); } }
    public FakeWorkbooks Workbooks { get { State.Check(); return new FakeWorkbooks(State); } }
    public FakeSheet ActiveSheet { get { State.Check(); return new FakeSheet(State, State.ActiveSheetName); } }
    public FakeRange ActiveCell { get { State.Check(); return new FakeRange(State, State.ActiveSheetName, "ACTIVE"); } }
    public object Run(string macro) { return RunN(macro, new object[0]); }
    public object Run(string macro, object a1) { return RunN(macro, new object[] { a1 }); }
    public object Run(string macro, object a1, object a2) { return RunN(macro, new object[] { a1, a2 }); }
    private object RunN(string macro, object[] args) {
        State.Check();
        if (State.BusyOnRun) throw new COMException("Call was rejected by callee", State.BusyCode);
        if (State.MacroMissing) throw new COMException("Cannot run the macro", -2146827284);
        State.RunCount++;
        State.LastRun = macro;
        string name = macro.Substring(macro.IndexOf('!') + 1);
        if (FakeState.IsFastName(name)) return State.RunMacroArgs(name, args);
        return State.RunMacro(name);
    }
}
"@

function global:New-FakeExcel {
    param([string]$ActiveSheet = "Skanowanie", [int]$Row = 3, [int]$Col = 2)
    $script:OpsBezZapisu = 0
    # szybka sciezka odbiornika: w trybie SKANER_FAST=1 atrapa ma makra v20; bez tego udaje stary plik i odbiornik nie probuje szybkich makr
    $script:FastWb = ""
    $script:UsedFast = $false
    if ($global:FastMode) { $script:FastOffUntil = [DateTime]::MinValue } else { $script:FastOffUntil = [DateTime]::MaxValue }
    $st = New-Object FakeState
    $st.FastMacros = $global:FastMode
    $st.ActiveSheetName = $ActiveSheet
    $st.Row = $Row
    $st.Col = $Col
    $st.Hwnd = [int64][SkanerWin32]::GetForegroundWindow().ToInt64()
    # tablica 2D indeksowana od 1 - tak jak zwraca Excel (Range.Value2)
    $rows = @(
        @(2, "SOKOŁÓW PARÓWKI", "5900000000017", 25.0, "szt.", 0.05, 4.5),
        @(3, "BANANY", $null, 1.5, "kg", 0.05, 5.99),
        @(4, "SER ŻÓŁTY", "0123456789012", 10.0, "szt.", 0.23, 12.5),
        @(5, "MLEKO", 5901234123457.0, 3.0, "l", 0.08, 3.2),
        @(6, "CHLEB", "5900000000024", 7.0, "szt.", "5%", 4.0),
        @(7, "SER GOUDA", $null, 4.0, "kg", 0.05, 39.9),
        @(8, "+PROMOCJA KAWA", "5900000000031", 2.0, "szt.", 0.23, 20.0)
    )
    foreach ($rw in $rows) {
        for ($c = 1; $c -le 6; $c++) { $st.Baza.SetValue($rw[$c], [int]$rw[0], $c + 1) }
    }
    return (New-Object FakeExcel -ArgumentList $st)
}

function global:Get-Excel { return $global:FakeXl }

function global:T([string]$line) { return (Handle-Line $line) }

$code = "5900000000017"
$tab = "`t"

# --- 1. polecenia podstawowe ---
$global:FakeXl = New-FakeExcel
Check "zly PIN"                  (T "9999|PING|").Reply ("ERR" + $tab + "Zły PIN.")
Check "pusta wiadomosc"          (T "").Reply ("ERR" + $tab + "Pusta wiadomość.")
Check "zly format"               (T "abc").Reply ("ERR" + $tab + "Zły format wiadomości.")
Check "nieznane polecenie"       (T "1234|FOO|x").Reply ("ERR" + $tab + "Nieznane polecenie.")
Check "PING z Excelem (arkusz Skanowanie)" (T "1234|PING|").Reply ("OK" + $tab + "PING" + $tab + "COM" + $tab + "ADD" + $tab + "8" + $tab + "0" + $tab + "1" + $tab + "" + $tab + "0")
$global:FakeXl = New-FakeExcel -ActiveSheet "Usuwanie"
Check "PING - arkusz Usuwanie"   (T "1234|PING|").Reply ("OK" + $tab + "PING" + $tab + "COM" + $tab + "REMOVE" + $tab + "8" + $tab + "0" + $tab + "1" + $tab + "" + $tab + "0")
$global:FakeXl = New-FakeExcel -ActiveSheet "Baza"
Check "PING - inny arkusz"       (T "1234|PING|").Reply ("OK" + $tab + "PING" + $tab + "COM" + $tab + "OTHER" + $tab + "8" + $tab + "0" + $tab + "1" + $tab + "" + $tab + "0")
$global:FakeXl = New-FakeExcel
Check "PING FULL - wersja modulu makr" (T "1234|PING|FULL").Reply ("OK" + $tab + "PING" + $tab + "COM" + $tab + "ADD" + $tab + "8" + $tab + "2" + $tab + "1" + $tab + "" + $tab + "0")
$global:FakeXl.State.TelefonMissing = $true
Check "PING FULL - brak modulu makr (KOD 7)" (T "1234|PING|FULL").Reply ("OK" + $tab + "PING" + $tab + "COM" + $tab + "ADD" + $tab + "8" + $tab + "0" + $tab + "1" + $tab + "" + $tab + "0")
$global:FakeXl = $null
Check "PING bez Excela"          (T "1234|PING|").Reply ("OK" + $tab + "PING" + $tab + "NOCOM" + $tab + "NONE" + $tab + "8" + $tab + "0" + $tab + "" + $tab + "" + $tab + "0")

# --- 2. skan: bez Excela ---
$r = T "1234|SCAN|$code"
Check "SCAN bez Excela - odpowiedz"  $r.Reply ("OK" + $tab + "TYPED")
Check "SCAN bez Excela - wpisanie"   $r.Tekst ($code + "{ENTER}")

# --- 3. skan: z Excelem ---
$global:FakeXl = New-FakeExcel
$r = T "1234|SCAN|$code"
Check "SCAN znaleziony - odpowiedz" $r.Reply ("OK" + $tab + "FOUND" + $tab + "ADD" + $tab + "SOKOŁÓW PARÓWKI" + $tab + "25" + $tab + "szt." + $tab + "4.5" + $tab + "5%" + $tab + "2" + $tab + "5900000000017")
Check "SCAN znaleziony - wpisanie"  $r.Tekst ($code + "{ENTER}")

$r = T "1234|SCAN|123456789012"
Check "SCAN UPC-A 12 cyfr dopasowany do EAN z zerem - odpowiedz" $r.Reply ("OK" + $tab + "FOUND" + $tab + "ADD" + $tab + "SER ŻÓŁTY" + $tab + "10" + $tab + "szt." + $tab + "12.5" + $tab + "23%" + $tab + "4" + $tab + "0123456789012")
Check "SCAN UPC-A - wpisuje kod z bazy"                           $r.Tekst "0123456789012{ENTER}"

$r = T "1234|SCAN|5901234123457"
Check "SCAN kod zapisany w komorce jako liczba" $r.Reply ("OK" + $tab + "FOUND" + $tab + "ADD" + $tab + "MLEKO" + $tab + "3" + $tab + "l" + $tab + "3.2" + $tab + "8%" + $tab + "5" + $tab + "5901234123457")

$r = T "1234|SCAN|5900000000024"
Check "SCAN VAT zapisany jako tekst" $r.Reply ("OK" + $tab + "FOUND" + $tab + "ADD" + $tab + "CHLEB" + $tab + "7" + $tab + "szt." + $tab + "4" + $tab + "5%" + $tab + "6" + $tab + "5900000000024")

$r = T "1234|SCAN|5909999999999"
Check "SCAN nieznany - odpowiedz" $r.Reply ("OK" + $tab + "NOTFOUND" + $tab + "ADD")
Check "SCAN nieznany - nic nie wpisuje (telefon pyta o nowy produkt)" ($null -eq $r.Tekst) $true

Check "SCAN niedozwolone znaki (+)"      (T "1234|SCAN|12+3").Reply ("ERR" + $tab + "Kod zawiera niedozwolone znaki.")
Check "SCAN niedozwolone znaki ({ENTER})" (T "1234|SCAN|{ENTER}").Reply ("ERR" + $tab + "Kod zawiera niedozwolone znaki.")
Check "SCAN pusty kod"                    (T "1234|SCAN|").Reply ("ERR" + $tab + "Kod zawiera niedozwolone znaki.")

# --- 4. tryby i blokady ---
$global:FakeXl = New-FakeExcel -ActiveSheet "Usuwanie"
$r = T "1234|SCAN|$code"
Check "tryb USUWANIE" $r.Reply ("OK" + $tab + "FOUND" + $tab + "REMOVE" + $tab + "SOKOŁÓW PARÓWKI" + $tab + "25" + $tab + "szt." + $tab + "4.5" + $tab + "5%" + $tab + "2" + $tab + "5900000000017")

$global:FakeXl = New-FakeExcel -ActiveSheet "Baza" -Row 10 -Col 3
$r = T "1234|SCAN|$code"
Check "inny arkusz - tryb OTHER" $r.Reply ("OK" + $tab + "FOUND" + $tab + "OTHER" + $tab + "SOKOŁÓW PARÓWKI" + $tab + "25" + $tab + "szt." + $tab + "4.5" + $tab + "5%" + $tab + "2" + $tab + "5900000000017")

$global:FakeXl = New-FakeExcel -ActiveSheet "Skanowanie" -Row 3 -Col 3
$r = T "1234|SCAN|$code"
Check "kursor w polu Ilosc - BUSY WAITING" $r.Reply ("BUSY" + $tab + "WAITING")
Check "kursor w polu Ilosc - nic nie wpisuje" ($null -eq $r.Tekst) $true

$global:FakeXl = New-FakeExcel
$global:FakeXl.State.Hwnd = 999999
$r = T "1234|SCAN|$code"
Check "inne okno na wierzchu - BUSY FOCUS" $r.Reply ("BUSY" + $tab + "FOCUS")
Check "inne okno na wierzchu - nic nie wpisuje" ($null -eq $r.Tekst) $true

foreach ($hr in @(-2147418111, -2146777998, -2147417846)) {
    $global:FakeXl = New-FakeExcel
    $global:FakeXl.State.BusyHr = $hr
    $r = T "1234|SCAN|$code"
    Check ("Excel zajety (HRESULT " + $hr + ") - BUSY EXCEL") $r.Reply ("BUSY" + $tab + "EXCEL")
    Check ("Excel zajety (HRESULT " + $hr + ") - nic nie wpisuje") ($null -eq $r.Tekst) $true
}
$global:FakeXl = New-FakeExcel
$global:FakeXl.State.BusyHr = -2147418111
Check "PING gdy Excel zajety" (T "1234|PING|").Reply ("OK" + $tab + "PING" + $tab + "COM" + $tab + "NONE" + $tab + "8" + $tab + "0" + $tab + "" + $tab + "" + $tab + "0")

# Excel zajmuje sie dopiero przy czytaniu Bazy (po tym, jak odpowiadal na wczesniejsze pytania)
$global:FakeXl = New-FakeExcel
$global:FakeXl.State.BusyOnBaza = $true
$r = T "1234|SCAN|$code"
Check "Excel zajety przy czytaniu Bazy - BUSY EXCEL" $r.Reply ("BUSY" + $tab + "EXCEL")
Check "Excel zajety przy czytaniu Bazy - nic nie wpisuje" ($null -eq $r.Tekst) $true

# --- 5. ilosc z telefonu ---
$global:FakeXl = New-FakeExcel
$st = $global:FakeXl.State
$st.Cells["Skanowanie!B3"] = $code
$st.Row = 3; $st.Col = 3
$r = T "1234|QTY|2"
Check "QTY dodaje - odpowiedz" $r.Reply ("OK" + $tab + "DONE" + $tab + "Dodano 2 szt. do: SOKOŁÓW PARÓWKI (bylo 25, jest 27)")
Check "QTY dodaje - stan w Bazie" ([double]$st.Baza.GetValue(2, 4)) 27.0
Check "QTY - B3 wyczyszczone" ($null -eq $st.Cells["Skanowanie!B3"]) $true

$global:FakeXl = New-FakeExcel -ActiveSheet "Usuwanie"
$st = $global:FakeXl.State
$st.Cells["Usuwanie!B3"] = $code
$r = T "1234|QTY|1.5"
Check "QTY ulamek w arkuszu Usuwanie" $r.Reply ("OK" + $tab + "DONE" + $tab + "Usunieto 1.5 szt. do: SOKOŁÓW PARÓWKI (bylo 25, jest 23.5)")

$global:FakeXl = New-FakeExcel
Check "QTY bez zeskanowanego kodu" (T "1234|QTY|2").Reply ("ERR" + $tab + "Najpierw zeskanuj kod produktu.")
Check "QTY niepoprawna (abc)" (T "1234|QTY|abc").Reply ("ERR" + $tab + "Nieprawidłowa ilość.")
Check "QTY niepoprawna (0)"   (T "1234|QTY|0").Reply ("ERR" + $tab + "Nieprawidłowa ilość.")
Check "QTY niepoprawna (-1)"  (T "1234|QTY|-1").Reply ("ERR" + $tab + "Nieprawidłowa ilość.")

$global:FakeXl = New-FakeExcel -ActiveSheet "Baza"
$global:FakeXl.State.Cells["Baza!B3"] = $code
Check "QTY w arkuszu Baza" (T "1234|QTY|2").Reply ("ERR" + $tab + "W Excelu aktywny jest arkusz 'Baza'. Przejdź do Skanowania lub Usuwania.")

$global:FakeXl = New-FakeExcel
$global:FakeXl.State.Cells["Skanowanie!B3"] = $code
$global:FakeXl.State.RefuseQty = $true
Check "QTY odrzucona przez makro" (T "1234|QTY|2").Reply ("ERR" + $tab + "Excel nie przyjął ilości. Sprawdź komunikat na komputerze.")

$global:FakeXl = New-FakeExcel
$global:FakeXl.State.Cells["Skanowanie!B3"] = $code
$global:FakeXl.State.BusyHr = -2147418111
Check "QTY gdy Excel zajety" (T "1234|QTY|2").Reply ("BUSY" + $tab + "EXCEL")

$global:FakeXl = New-FakeExcel
$global:FakeXl.State.Cells["Skanowanie!B3"] = $code
$global:FakeXl.State.BusyOnSetC3 = $true
Check "QTY - Excel zajety dopiero przy wpisywaniu ilosci" (T "1234|QTY|2").Reply ("BUSY" + $tab + "EXCEL")
Check "QTY zajety - stan w Bazie bez zmian" ([double]$global:FakeXl.State.Baza.GetValue(2, 4)) 25.0

$global:FakeXl = $null
Check "QTY bez Excela" (T "1234|QTY|2").Reply ("ERR" + $tab + "Odbiornik nie widzi otwartego Excela.")

# --- 6. anulowanie ---
$global:FakeXl = New-FakeExcel
$st = $global:FakeXl.State
$st.Cells["Skanowanie!B3"] = $code
$st.Row = 3; $st.Col = 3
Check "CANCEL - odpowiedz" (T "1234|CANCEL|").Reply ("OK" + $tab + "CANCELED")
Check "CANCEL - B3 wyczyszczone" ($null -eq $st.Cells["Skanowanie!B3"]) $true
Check "CANCEL - kursor wrocil do B3" ("" + $st.Row + "," + $st.Col) "3,2"

# --- 6b. prawdziwy obiekt COM (ADODB / Scripting.Dictionary): odczyt wlasciwosci musi zglaszac blad ---
function global:Get-Err($sb) {
    try { & $sb; return $null } catch { return $_.Exception }
}
function global:Find-Hr($ex) {
    while ($null -ne $ex) { if ($ex -is [System.Runtime.InteropServices.COMException]) { return $ex.HResult }; $ex = $ex.InnerException }
    return 0
}
$rs = $null; $dic = $null
try { $rs = New-Object -ComObject ADODB.Recordset } catch { Write-Output "INFO  ADODB niedostepny - pomijam testy prawdziwego COM" }
try { $dic = New-Object -ComObject Scripting.Dictionary } catch { Write-Output "INFO  Scripting.Dictionary niedostepny" }
if ($null -ne $rs) {
    $direct = $rs.EOF
    Write-Output ("INFO  PowerShell przy odczycie wlasciwosci COM bez Get-P: " + $(if ($null -eq $direct) { 'po cichu zwraca $null (dlatego odbiornik uzywa Get-P)' } else { 'zglasza wartosc' }))
    $ex = Get-Err { $null = Get-P $rs "EOF" }
    Check "Get-P: blad odczytu wlasciwosci COM jest zglaszany" ($null -ne $ex) $true
    Check "Get-P: wyjatek niesie kod HRESULT z COM (adErrObjectClosed)" (Find-Hr $ex) (-2146824584)
    $ex = Get-Err { Set-P $rs "AbsolutePosition" 1 }
    Check "Set-P: blad zapisu wlasciwosci COM jest zglaszany" ($null -ne $ex) $true
    $ex = Get-Err { $rs.MoveFirst() }
    Check "metoda COM (np. ClearContents/Select) zglasza blad wyjatkiem" ($null -ne $ex) $true
}
if ($null -ne $dic) {
    $dic.Add("a", "wartosc")
    Check "Get-P: odczyt wlasciwosci COM (Count)"          ([int](Get-P $dic "Count")) 1
    Check "Get-P: wlasciwosc COM z parametrem (Item)"      ([string](Get-P $dic "Item" @("a"))) "wartosc"
    $dic2 = New-Object -ComObject Scripting.Dictionary
    Set-P $dic2 "CompareMode" 1
    Check "Set-P: zapis wlasciwosci COM (CompareMode)"     ([int](Get-P $dic2 "CompareMode")) 1
}

# --- 6c. okna tego samego programu (Excel w trybie wielu okien) ---
Add-Type -AssemblyName System.Windows.Forms
Add-Type @"
using System;
using System.Runtime.InteropServices;
public class TestWin32 {
    [DllImport("user32.dll")]
    public static extern IntPtr GetDesktopWindow();
}
"@
$f1 = New-Object System.Windows.Forms.Form
$f2 = New-Object System.Windows.Forms.Form
$h1 = $f1.Handle.ToInt64()
$h2 = $f2.Handle.ToInt64()
$hd = [TestWin32]::GetDesktopWindow().ToInt64()
Check "Test-SameApp: to samo okno"                         (Test-SameApp $h1 $h1) $true
Check "Test-SameApp: dwa okna tego samego procesu"         (Test-SameApp $h1 $h2) $true
Check "Test-SameApp: okno innego procesu (pulpit)"         (Test-SameApp $h1 $hd) $false
Check "Test-SameApp: nieistniejace okno"                   (Test-SameApp $h1 999999) $false
$global:FakeXl = New-FakeExcel
$global:FakeXl.State.Hwnd = $h2
$null = [SkanerWin32]::GetForegroundWindow()
$f1.Dispose(); $f2.Dispose()

# --- 6d. nowe polecenia v3 ---
function global:Fields([string]$reply) { return $reply.Split("`t") }

# Remove-Diacritics
Check "Remove-Diacritics: polskie znaki" (Remove-Diacritics "ŁÓDŹ Żółć Gęślą Jaźń ĄĘŚĆŃ") "lodz zolc gesla jazn aescn"
Check "Remove-Diacritics: zwykly tekst"  (Remove-Diacritics "Parówki ABC 12") "parowki abc 12"

# --- tryb Dodaj/Usun ---
$global:FakeXl = New-FakeExcel
$st = $global:FakeXl.State
$st.Cells["Skanowanie!B3"] = "123"; $st.Cells["Skanowanie!C3"] = "2"; $st.Cells["Usuwanie!B3"] = "456"
$r = T "1234|MODE|REMOVE"
Check "MODE REMOVE - odpowiedz"           $r.Reply ("OK" + $tab + "MODE" + $tab + "REMOVE")
Check "MODE REMOVE - aktywny arkusz"      $st.ActiveSheetName "Usuwanie"
Check "MODE REMOVE - kursor w B3"         ("" + $st.Row + "," + $st.Col) "3,2"
Check "MODE - czysci oczekujace pozycje"  (($null -eq $st.Cells["Skanowanie!B3"]) -and ($null -eq $st.Cells["Skanowanie!C3"]) -and ($null -eq $st.Cells["Usuwanie!B3"])) $true
$r = T "1234|MODE|ADD"
Check "MODE ADD - odpowiedz"              $r.Reply ("OK" + $tab + "MODE" + $tab + "ADD")
Check "MODE ADD - aktywny arkusz"         $st.ActiveSheetName "Skanowanie"
Check "MODE - nieznany tryb"              (T "1234|MODE|XYZ").Reply ("ERR" + $tab + "Nieznany tryb.")
$st.BusyHr = -2147418111
Check "MODE gdy Excel zajety"             (T "1234|MODE|REMOVE").Reply ("BUSY" + $tab + "EXCEL")
$global:FakeXl = $null
Check "MODE bez Excela"                   (T "1234|MODE|REMOVE").Reply ("ERR" + $tab + "Odbiornik nie widzi otwartego Excela.")

# --- tryb NOWY PRODUKT (arkusz "Nowy produkt") ---
$global:FakeXl = New-FakeExcel
$st = $global:FakeXl.State
$st.Cells["Skanowanie!B3"] = "123"
$r = T "1234|MODE|NEWPROD"
Check "MODE NEWPROD - odpowiedz"          $r.Reply ("OK" + $tab + "MODE" + $tab + "NEWPROD")
Check "MODE NEWPROD - aktywny arkusz"     $st.ActiveSheetName "Nowy produkt"
Check "MODE NEWPROD - kursor w B3"        ("" + $st.Row + "," + $st.Col) "3,2"
Check "MODE NEWPROD - czysci oczekujace pozycje" ($null -eq $st.Cells["Skanowanie!B3"]) $true
Check "PING - arkusz Nowy produkt"        (T "1234|PING|").Reply ("OK" + $tab + "PING" + $tab + "COM" + $tab + "NEWPROD" + $tab + "8" + $tab + "0" + $tab + "1" + $tab + "" + $tab + "0")
$r = T "1234|SCAN|5900000000017"
Check "SCAN w trybie NEWPROD - znany kod" $r.Reply ("OK" + $tab + "FOUND" + $tab + "NEWPROD" + $tab + "SOKOŁÓW PARÓWKI" + $tab + "25" + $tab + "szt." + $tab + "4.5" + $tab + "5%" + $tab + "2" + $tab + "5900000000017")
Check "SCAN w trybie NEWPROD - nic nie wpisano klawiatura" ($null -eq $r.Tekst) $true
$r = T "1234|SCAN|7777777777777"
Check "SCAN w trybie NEWPROD - nieznany kod" $r.Reply ("OK" + $tab + "NOTFOUND" + $tab + "NEWPROD")
Check "SCAN w trybie NEWPROD - nic nie wpisano (nieznany)" ($null -eq $r.Tekst) $true
$st.Hwnd = 999999
$r = T "1234|SCAN|7777777777777"
Check "SCAN w trybie NEWPROD - dziala bez Excela na wierzchu" $r.Reply ("OK" + $tab + "NOTFOUND" + $tab + "NEWPROD")
$st.Cells["Nowy produkt!B4"] = "recznie wpisana nazwa"
$null = T "1234|MODE|NEWPROD"
Check "MODE NEWPROD - nie kasuje formularza wpisanego recznie" $st.Cells["Nowy produkt!B4"] "recznie wpisana nazwa"
$st.Cells["Nowy produkt!B4"] = $null
$r = T "1234|SELECT|2"
Check "SELECT w trybie NEWPROD - czytelny blad" $r.Reply ("ERR" + $tab + "W Excelu aktywny jest arkusz 'Nowy produkt'. Wybierz tryb Dodawanie lub Usuwanie.")
$r = T "1234|MODE|ADD"
Check "MODE ADD po NEWPROD"               ($r.Reply + "|" + $st.ActiveSheetName) ("OK" + $tab + "MODE" + $tab + "ADD|Skanowanie")

# dodanie produktu w trybie NEWPROD: po dodaniu wracamy do arkusza "Nowy produkt", kursor w B3
function global:Np([string]$code, [string]$name, [string]$qty, [string]$unit, [string]$vat, [string]$price) {
    return ("1234|ADDPROD|" + $code + "`t" + $name + "`t" + $qty + "`t" + $unit + "`t" + $vat + "`t" + $price)
}
$global:FakeXl = New-FakeExcel -ActiveSheet "Nowy produkt"
$st = $global:FakeXl.State
$r = T (Np "" "CIASTO DROZDZOWE" "3" "szt." "5" "8.5")
Check "ADDPROD w trybie NEWPROD (bez kodu) - odpowiedz" ($r.Reply.StartsWith("OK" + $tab + "ADDED")) $true
Check "ADDPROD w trybie NEWPROD - wrocono do arkusza Nowy produkt" ($st.ActiveSheetName + "|" + $st.Row + "," + $st.Col) "Nowy produkt|3,2"
Check "ADDPROD w trybie NEWPROD - produkt w Bazie" ([string]$st.Baza.GetValue(9, 2) + "|" + ($null -eq $st.Baza.GetValue(9, 3)) + "|" + [string]$st.Baza.GetValue(9, 4)) "CIASTO DROZDZOWE|True|3"
Check "ADDPROD w trybie NEWPROD - formularz wyczyszczony" (($null -eq $st.Cells["Nowy produkt!B3"]) -and ($null -eq $st.Cells["Nowy produkt!B4"])) $true
$st.Hwnd = 999999
$r = T (Np "5900009000001" "BULKA MASLANA" "10" "szt." "5" "0.9")
Check "ADDPROD w trybie NEWPROD z kodem" ($r.Reply.StartsWith("OK" + $tab + "ADDED") -and $st.ActiveSheetName -eq "Nowy produkt") $true

# --- szukanie po nazwie ---
$global:FakeXl = New-FakeExcel
$p = ("SOKOŁÓW PARÓWKI")
Check "SEARCH bez polskich znakow"        (T "1234|SEARCH|parowki").Reply ("OK" + $tab + "LIST" + $tab + "1" + $tab + "2" + $tab + $p + $tab + "25" + $tab + "szt." + $tab + "4.5" + $tab + "5%")
Check "SEARCH wielkie litery i ł"          (T "1234|SEARCH|SOKOLOW").Reply ("OK" + $tab + "LIST" + $tab + "1" + $tab + "2" + $tab + $p + $tab + "25" + $tab + "szt." + $tab + "4.5" + $tab + "5%")
Check "SEARCH kilka slow w dowolnej kolejnosci" (T "1234|SEARCH|parowki  sokolow").Reply ("OK" + $tab + "LIST" + $tab + "1" + $tab + "2" + $tab + $p + $tab + "25" + $tab + "szt." + $tab + "4.5" + $tab + "5%")
Check "SEARCH produkt bez kodu (kg)"       (T "1234|SEARCH|banan").Reply ("OK" + $tab + "LIST" + $tab + "1" + $tab + "3" + $tab + "BANANY" + $tab + "1.5" + $tab + "kg" + $tab + "5.99" + $tab + "5%")
$f = Fields (T "1234|SEARCH|ser").Reply
Check "SEARCH ser - liczba wynikow"        $f[2] "2"
Check "SEARCH ser - pierwszy wynik"        ($f[3] + "/" + $f[4]) "4/SER ŻÓŁTY"
Check "SEARCH ser - drugi wynik"           ($f[9] + "/" + $f[10] + "/" + $f[14]) "7/SER GOUDA/5%"
Check "SEARCH bez wynikow"                 (T "1234|SEARCH|zzzzzz").Reply ("OK" + $tab + "LIST" + $tab + "0")
Check "SEARCH za krotki"                   (T "1234|SEARCH|a").Reply ("ERR" + $tab + "Wpisz co najmniej 2 znaki.")
Check "SEARCH za dlugi"                    (T ("1234|SEARCH|" + ("a" * 61))).Reply ("ERR" + $tab + "Nieprawidłowy tekst szukania.")
# limit wynikow
for ($i = 0; $i -lt 20; $i++) { $global:FakeXl.State.Baza.SetValue(("TESTOWY " + $i), (100 + $i), 2); $global:FakeXl.State.Baza.SetValue(1.0, (100 + $i), 4) }
$f = Fields (T "1234|SEARCH|testowy").Reply
Check "SEARCH limit - calkowita liczba"    $f[2] "20"
Check "SEARCH limit - tylko 15 pozycji"    $f.Count (3 + 15 * 6)
Check "SEARCH - pozycja z pustym stanem/cena" $f[4] "TESTOWY 0"
$global:FakeXl.State.BusyOnBaza = $true
Check "SEARCH gdy Excel zajety"            (T "1234|SEARCH|ser").Reply ("BUSY" + $tab + "EXCEL")
$global:FakeXl.State.BusyOnBaza = $false
$global:FakeXl.State.ActiveSheetName = "Baza"
Check "SEARCH dziala tez na innym arkuszu" ((Fields (T "1234|SEARCH|ser").Reply)[2]) "2"

# --- wybor produktu z listy ---
$global:FakeXl = New-FakeExcel
$st = $global:FakeXl.State
$r = T "1234|SELECT|3"
Check "SELECT - odpowiedz (produkt bez kodu)" $r.Reply ("OK" + $tab + "FOUND" + $tab + "ADD" + $tab + "BANANY" + $tab + "1.5" + $tab + "kg" + $tab + "5.99" + $tab + "5%" + $tab + "3" + $tab + "")
Check "SELECT - nic nie wpisuje klawiatura"   ($null -eq $r.Tekst) $true
Check "SELECT - B3 z numerem wiersza"         $st.Cells["Skanowanie!B3"] "BANANY (#3)"
Check "SELECT - kursor w polu Ilosc"          ("" + $st.Row + "," + $st.Col) "3,3"
$r = T "1234|QTY|1.5"
Check "SELECT potem QTY - odpowiedz"          $r.Reply ("OK" + $tab + "DONE" + $tab + "Dodano 1.5 szt. do: BANANY (bylo 1.5, jest 3)")

$global:FakeXl = New-FakeExcel -ActiveSheet "Usuwanie"
$st = $global:FakeXl.State
$r = T "1234|SELECT|8"
Check "SELECT nazwa zaczynajaca sie od + - sam numer" $st.Cells["Usuwanie!B3"] "(#8)"
Check "SELECT w trybie Usuwanie"              $r.Reply ("OK" + $tab + "FOUND" + $tab + "REMOVE" + $tab + "+PROMOCJA KAWA" + $tab + "2" + $tab + "szt." + $tab + "20" + $tab + "23%" + $tab + "8" + $tab + "5900000000031")

$global:FakeXl = New-FakeExcel -ActiveSheet "Skanowanie" -Row 3 -Col 3
Check "SELECT gdy kursor czeka w polu Ilosc"  (T "1234|SELECT|3").Reply ("BUSY" + $tab + "WAITING")
$global:FakeXl = New-FakeExcel -ActiveSheet "Baza"
Check "SELECT w arkuszu Baza"                 (T "1234|SELECT|3").Reply ("ERR" + $tab + "W Excelu aktywny jest arkusz 'Baza'. Wybierz tryb Dodawanie lub Usuwanie.")
$global:FakeXl = New-FakeExcel
Check "SELECT - nie liczba"                   (T "1234|SELECT|abc").Reply ("ERR" + $tab + "Nieprawidłowy numer produktu.")
Check "SELECT - numer poza zakresem"          (T "1234|SELECT|1").Reply ("ERR" + $tab + "Nieprawidłowy numer produktu.")
Check "SELECT - pusty wiersz (lista nieaktualna)" (T "1234|SELECT|50").Reply ("OK" + $tab + "STALE" + $tab + "Tego produktu nie ma już w Bazie. Odświeżam listę.")
$global:FakeXl.State.RefuseSelect = $true
Check "SELECT odrzucony przez makro"          (T "1234|SELECT|3").Reply ("ERR" + $tab + "Excel nie przyjął produktu. Sprawdź komunikat na komputerze.")
Check "SELECT odrzucony - B3 wyczyszczone"    ($null -eq $global:FakeXl.State.Cells["Skanowanie!B3"]) $true
$global:FakeXl = New-FakeExcel
$global:FakeXl.State.BusyHr = -2147418111
Check "SELECT gdy Excel zajety"               (T "1234|SELECT|3").Reply ("BUSY" + $tab + "EXCEL")

# --- nowy produkt z telefonu ---
function global:Np([string]$code, [string]$name, [string]$qty, [string]$unit, [string]$vat, [string]$price) {
    return ("1234|ADDPROD|" + $code + "`t" + $name + "`t" + $qty + "`t" + $unit + "`t" + $vat + "`t" + $price)
}
$global:FakeXl = New-FakeExcel
$st = $global:FakeXl.State
$r = T (Np "5900001000011" "NOWA BULKA" "12" "szt." "5" "1.2")
Check "ADDPROD - odpowiedz"                   $r.Reply ("OK" + $tab + "ADDED" + $tab + "Dodano do bazy: NOWA BULKA (5900001000011), wiersz 9")
Check "ADDPROD - wiersz w Bazie"              ([string]$st.Baza.GetValue(9, 2) + "|" + [string]$st.Baza.GetValue(9, 3) + "|" + [string]$st.Baza.GetValue(9, 4) + "|" + [string]$st.Baza.GetValue(9, 5) + "|" + [string]$st.Baza.GetValue(9, 6) + "|" + [string]$st.Baza.GetValue(9, 7)) "NOWA BULKA|5900001000011|12|szt.|0.05|1.2"
Check "ADDPROD - uruchomiono makro DodajNowyProdukt" $st.LastRun "'magazyn.xlsm'!DodajNowyProdukt"
Check "ADDPROD - formularz wyczyszczony"      (($null -eq $st.Cells["Nowy produkt!B3"]) -and ($null -eq $st.Cells["Nowy produkt!B4"]) -and ($null -eq $st.Cells["Nowy produkt!B8"])) $true
Check "ADDPROD - wrocono do arkusza Skanowanie" $st.ActiveSheetName "Skanowanie"
Check "ADDPROD - kursor w B3"                 ("" + $st.Row + "," + $st.Col) "3,2"
$r = T "1234|SCAN|5900001000011"
Check "ADDPROD - nowy produkt od razu do zeskanowania" $r.Reply ("OK" + $tab + "FOUND" + $tab + "ADD" + $tab + "NOWA BULKA" + $tab + "12" + $tab + "szt." + $tab + "1.2" + $tab + "5%" + $tab + "9" + $tab + "5900001000011")

$r = T (Np "" "WEDLINA NA WAGE" "1.5" "kg" "8" "29.99")
Check "ADDPROD bez kodu (pusty pierwszy parametr) - odpowiedz" $r.Reply ("OK" + $tab + "ADDED" + $tab + "Dodano do bazy: WEDLINA NA WAGE (bez kodu), wiersz 10")
Check "ADDPROD bez kodu - ilosc ulamkowa i VAT"  ([string]$st.Baza.GetValue(10, 4) + "|" + [string]$st.Baza.GetValue(10, 6) + "|" + ($null -eq $st.Baza.GetValue(10, 3))) "1.5|0.08|True"

$global:FakeXl = New-FakeExcel -ActiveSheet "Usuwanie"
$r = T (Np "" "TEST USUWANIE" "0" "szt." "0" "0")
Check "ADDPROD w trybie Usuwanie - wraca do Usuwania" ($r.Reply.StartsWith("OK" + $tab + "ADDED") -and $global:FakeXl.State.ActiveSheetName -eq "Usuwanie") $true

$global:FakeXl = New-FakeExcel
$st = $global:FakeXl.State
Check "ADDPROD - duplikat kodu"               (T (Np "5900000000017" "INNY" "1" "szt." "5" "1")).Reply ("ERR" + $tab + "Produkt o tym kodzie już istnieje w bazie: SOKOŁÓW PARÓWKI.")
Check "ADDPROD - pusta nazwa"                 (T (Np "" "" "1" "szt." "5" "1")).Reply ("ERR" + $tab + "Wpisz nazwę produktu.")
Check "ADDPROD - nazwa zaczyna sie od ="       (T (Np "" "=SUMA(1)" "1" "szt." "5" "1")).Reply ("ERR" + $tab + "Nazwa nie może zaczynać się od znaku = + - lub @.")
Check "ADDPROD - za dluga nazwa"              (T (Np "" ("A" * 101) "1" "szt." "5" "1")).Reply ("ERR" + $tab + "Nazwa produktu jest za długa (maksymalnie 100 znaków).")
Check "ADDPROD - kod z niedozwolonym znakiem" (T (Np "12+3" "X" "1" "szt." "5" "1")).Reply ("ERR" + $tab + "Kod zawiera niedozwolone znaki.")
Check "ADDPROD - ulamek dla szt."             (T (Np "" "X" "1.5" "szt." "5" "1")).Reply ("ERR" + $tab + "Dla j.m. 'szt.' wpisz liczbę całkowitą (ułamki tylko dla kg, g, l, m).")
Check "ADDPROD - ujemna ilosc"                (T (Np "" "X" "-1" "szt." "5" "1")).Reply ("ERR" + $tab + "Ilość musi być liczbą nieujemną.")
Check "ADDPROD - zly VAT"                     (T (Np "" "X" "1" "szt." "7" "1")).Reply ("ERR" + $tab + "VAT musi wynosić 0%, 5%, 8% lub 23%.")
Check "ADDPROD - ujemna cena"                 (T (Np "" "X" "1" "szt." "5" "-1")).Reply ("ERR" + $tab + "Cena musi być liczbą nieujemną.")
Check "ADDPROD - zla jednostka"               (T (Np "" "X" "1" "szt 1" "5" "1")).Reply ("ERR" + $tab + "Nieprawidłowa jednostka miary (np. szt., op., kg).")
Check "ADDPROD - ilosc nie jest liczba"       (T (Np "" "X" "abc" "szt." "5" "1")).Reply ("ERR" + $tab + "Ilość, VAT i cena muszą być liczbami.")
Check "ADDPROD - zla liczba pol"              (T "1234|ADDPROD|a`tb`tc").Reply ("ERR" + $tab + "Nieprawidłowe dane produktu.")
Check "ADDPROD - bledy nie dotykaja Bazy"     ($null -eq $st.Baza.GetValue(9, 2)) $true
Check "ADDPROD - nie uruchomiono makra przy blednych danych" $st.RunCount 0

$st.Baza.SetValue("OSTATNI", 3000, 2)
Check "ADDPROD - baza pelna"                  (T (Np "" "X" "1" "szt." "5" "1")).Reply ("ERR" + $tab + "Baza jest pełna.")
$st.Baza.SetValue($null, 3000, 2)

$global:FakeXl = New-FakeExcel
$global:FakeXl.State.RefuseAdd = $true
$r = T (Np "" "X" "1" "szt." "5" "1")
Check "ADDPROD odrzucony przez makro"         $r.Reply ("ERR" + $tab + "Excel nie dodał produktu. Sprawdź komunikat na komputerze.")
Check "ADDPROD odrzucony - formularz posprzatany" ($null -eq $global:FakeXl.State.Cells["Nowy produkt!B4"]) $true

$global:FakeXl = New-FakeExcel
$global:FakeXl.State.MacroMissing = $true
$r = T (Np "" "X" "1" "szt." "5" "1")
Check "ADDPROD gdy makra wylaczone"           $r.Reply ("ERR" + $tab + "Excel nie uruchomił makra. Sprawdź, czy plik magazynu jest otwarty z włączonymi makrami (żółty pasek Włącz zawartość).")
Check "ADDPROD makra wylaczone - formularz posprzatany" ($null -eq $global:FakeXl.State.Cells["Nowy produkt!B4"]) $true

$global:FakeXl = New-FakeExcel
$global:FakeXl.State.BusyOnRun = $true
Check "ADDPROD - Excel zajety przy uruchamianiu makra" (T (Np "" "X" "1" "szt." "5" "1")).Reply ("BUSY" + $tab + "EXCEL")
Check "ADDPROD zajety - formularz posprzatany" ($null -eq $global:FakeXl.State.Cells["Nowy produkt!B4"]) $true
$global:FakeXl = New-FakeExcel
$global:FakeXl.State.BusyHr = -2147418111
Check "ADDPROD - Excel zajety"                (T (Np "" "X" "1" "szt." "5" "1")).Reply ("BUSY" + $tab + "EXCEL")
$global:FakeXl = $null
Check "ADDPROD bez Excela"                    (T (Np "" "X" "1" "szt." "5" "1")).Reply ("ERR" + $tab + "Odbiornik nie widzi otwartego Excela.")

# --- cofnij z telefonu ---
$global:FakeXl = New-FakeExcel
$st = $global:FakeXl.State
Check "UNDOINFO - nic do cofniecia"           (T "1234|UNDOINFO|").Reply ("OK" + $tab + "NOUNDO")
$st.Cells["Skanowanie!B3"] = $code
$st.Row = 3; $st.Col = 3
$null = T "1234|QTY|2"
Check "UNDOINFO - opis ostatniej operacji"    (T "1234|UNDOINFO|").Reply ("OK" + $tab + "UNDOINFO" + $tab + "Cofnac: DODANO 2 - SOKOŁÓW PARÓWKI")
$r = T "1234|UNDO|"
Check "UNDO - odpowiedz"                      $r.Reply ("OK" + $tab + "UNDONE" + $tab + "Cofnieto: DODANO - SOKOŁÓW PARÓWKI")
Check "UNDO - stan w Bazie przywrocony"      ([double]$st.Baza.GetValue(2, 4)) 25.0
Check "UNDO - drugi raz nie ma czego cofac"   (T "1234|UNDOINFO|").Reply ("OK" + $tab + "NOUNDO")
Check "UNDO - blad makra jest przekazany"     (T "1234|UNDO|").Reply ("ERR" + $tab + "Brak operacji do cofniecia.")
$null = T (Np "" "COFNIJ MNIE" "3" "szt." "5" "1")
$null = T "1234|UNDO|"
Check "UNDO - cofa dodanie nowego produktu"   ($null -eq $st.Baza.GetValue(9, 2)) $true
$st.TelefonMissing = $true
Check "UNDOINFO bez modulu KOD 7"             (T "1234|UNDOINFO|").Reply ("ERR" + $tab + "Cofanie z telefonu wymaga dodatkowego modułu makr w Excelu (KOD 7 - patrz instrukcja).")
Check "UNDO bez modulu KOD 7"                 (T "1234|UNDO|").Reply ("ERR" + $tab + "Cofanie z telefonu wymaga dodatkowego modułu makr w Excelu (KOD 7 - patrz instrukcja).")
$st.TelefonMissing = $false
$st.BusyOnRun = $true
Check "UNDOINFO gdy Excel zajety"             (T "1234|UNDOINFO|").Reply ("BUSY" + $tab + "EXCEL")
Check "UNDO gdy Excel zajety"                 (T "1234|UNDO|").Reply ("BUSY" + $tab + "EXCEL")
$global:FakeXl = $null
Check "UNDOINFO bez Excela"                   (T "1234|UNDOINFO|").Reply ("ERR" + $tab + "Odbiornik nie widzi otwartego Excela.")

# --- dane produktu i edycja z telefonu ---
function global:Ep([int]$row, [string]$orig, [string]$code, [string]$name, [string]$qty, [string]$unit, [string]$vat, [string]$price) {
    return ("1234|EDITPROD|" + $row + "`t" + $orig + "`t" + $code + "`t" + $name + "`t" + $qty + "`t" + $unit + "`t" + $vat + "`t" + $price)
}
$global:FakeXl = New-FakeExcel
$st = $global:FakeXl.State
Check "GETPROD - produkt z kodem tekstowym" (T "1234|GETPROD|2").Reply ("OK" + $tab + "PRODUCT" + $tab + "2" + $tab + "5900000000017" + $tab + "SOKOŁÓW PARÓWKI" + $tab + "25" + $tab + "szt." + $tab + "4.5" + $tab + "5%")
Check "GETPROD - kod zapisany jako liczba"  (T "1234|GETPROD|5").Reply ("OK" + $tab + "PRODUCT" + $tab + "5" + $tab + "5901234123457" + $tab + "MLEKO" + $tab + "3" + $tab + "l" + $tab + "3.2" + $tab + "8%")
Check "GETPROD - produkt bez kodu"         (T "1234|GETPROD|3").Reply ("OK" + $tab + "PRODUCT" + $tab + "3" + $tab + "" + $tab + "BANANY" + $tab + "1.5" + $tab + "kg" + $tab + "5.99" + $tab + "5%")
Check "GETPROD - pusty wiersz"              (T "1234|GETPROD|50").Reply ("ERR" + $tab + "Tego produktu nie ma już w Bazie. Wyszukaj ponownie.")
Check "GETPROD - zly numer"                 (T "1234|GETPROD|1").Reply ("ERR" + $tab + "Nieprawidłowy numer produktu.")
Check "GETPROD - nie liczba"                (T "1234|GETPROD|abc").Reply ("ERR" + $tab + "Nieprawidłowy numer produktu.")
$st.BusyHr = -2147418111
Check "GETPROD gdy Excel zajety"            (T "1234|GETPROD|2").Reply ("BUSY" + $tab + "EXCEL")

# zmiana samej ceny
$global:FakeXl = New-FakeExcel
$st = $global:FakeXl.State
$r = T (Ep 2 "SOKOŁÓW PARÓWKI" "5900000000017" "SOKOŁÓW PARÓWKI" "25" "szt." "5" "5.25")
Check "EDITPROD cena - odpowiedz"           $r.Reply ("OK" + $tab + "EDITED" + $tab + "Zapisano zmiany w: SOKOŁÓW PARÓWKI (cena)")
Check "EDITPROD cena - zapisana w Bazie"    ([double]$st.Baza.GetValue(2, 7)) 5.25
Check "EDITPROD cena - tylko jedno pole zapisane" $st.BazaWrites 1
Check "EDITPROD - uruchomiono autozapis"    $st.AutoSaves 1
Check "EDITPROD - pozostale pola bez zmian" ([string]$st.Baza.GetValue(2, 2) + "|" + [string]$st.Baza.GetValue(2, 3) + "|" + [string]$st.Baza.GetValue(2, 4) + "|" + [string]$st.Baza.GetValue(2, 5) + "|" + [string]$st.Baza.GetValue(2, 6)) "SOKOŁÓW PARÓWKI|5900000000017|25|szt.|0.05"

# wszystkie pola naraz
$r = T (Ep 2 "SOKOŁÓW PARÓWKI" "5900000000017" "SOKOŁÓW PARÓWKI CIENKIE" "30" "op." "23" "6")
Check "EDITPROD wszystko - odpowiedz"        $r.Reply ("OK" + $tab + "EDITED" + $tab + "Zapisano zmiany w: SOKOŁÓW PARÓWKI CIENKIE (nazwa, ilość, j.m., VAT, cena)")
$r = T (Ep 2 "SOKOŁÓW PARÓWKI CIENKIE" "5900009999999" "SOKOŁÓW PARÓWKI CIENKIE" "30" "op." "23" "6")
Check "EDITPROD zmiana kodu - odpowiedz"     $r.Reply ("OK" + $tab + "EDITED" + $tab + "Zapisano zmiany w: SOKOŁÓW PARÓWKI CIENKIE (kod)")
Check "EDITPROD wszystko - wiersz w Bazie"   ([string]$st.Baza.GetValue(2, 2) + "|" + [string]$st.Baza.GetValue(2, 3) + "|" + [string]$st.Baza.GetValue(2, 4) + "|" + [string]$st.Baza.GetValue(2, 5) + "|" + [string]$st.Baza.GetValue(2, 6) + "|" + [string]$st.Baza.GetValue(2, 7)) "SOKOŁÓW PARÓWKI CIENKIE|5900009999999|30|op.|0.23|6"
Check "EDITPROD - zeskanowanie nowego kodu"  ((T "1234|SCAN|5900009999999").Reply.StartsWith("OK" + $tab + "FOUND" + $tab + "ADD" + $tab + "SOKOŁÓW PARÓWKI CIENKIE")) $true

# bez zmian
$global:FakeXl = New-FakeExcel
$st = $global:FakeXl.State
Check "EDITPROD bez zmian - odpowiedz"      (T (Ep 2 "SOKOŁÓW PARÓWKI" "5900000000017" "SOKOŁÓW PARÓWKI" "25" "szt." "5" "4.5")).Reply ("OK" + $tab + "EDITED" + $tab + "Bez zmian.")
Check "EDITPROD bez zmian - nic nie zapisano i brak autozapisu" ("" + $st.BazaWrites + "," + $st.AutoSaves) "0,0"
Check "EDITPROD VAT zapisany jako tekst 5% = bez zmian" (T (Ep 6 "CHLEB" "5900000000024" "CHLEB" "7" "szt." "5" "4")).Reply ("OK" + $tab + "EDITED" + $tab + "Bez zmian.")
Check "EDITPROD jednostka wielkimi literami = bez zmian" (T (Ep 2 "SOKOŁÓW PARÓWKI" "5900000000017" "SOKOŁÓW PARÓWKI" "25" "SZT." "5" "4.5")).Reply ("OK" + $tab + "EDITED" + $tab + "Bez zmian.")

# kod zapisany jako liczba zostaje liczba, gdy go nie zmieniamy
$r = T (Ep 5 "MLEKO" "5901234123457" "MLEKO 3,2%" "3" "l" "8" "3.2")
Check "EDITPROD sama nazwa - odpowiedz"     $r.Reply ("OK" + $tab + "EDITED" + $tab + "Zapisano zmiany w: MLEKO 3,2% (nazwa)")
Check "EDITPROD - kod liczbowy nietkniety"  ($st.Baza.GetValue(5, 3) -is [double]) $true

# dopisanie kodu produktowi bez kodu i usuniecie kodu
$r = T (Ep 3 "BANANY" "" "BANANY" "1.5" "kg" "5" "5.99")
Check "EDITPROD - bez zmian dla produktu bez kodu" $r.Reply ("OK" + $tab + "EDITED" + $tab + "Bez zmian.")
$r = T (Ep 3 "BANANY" "2000001000007" "BANANY" "2.25" "kg" "5" "5.99")
Check "EDITPROD - dodanie kodu i zmiana ilosci" $r.Reply ("OK" + $tab + "EDITED" + $tab + "Zapisano zmiany w: BANANY (kod, ilość)")
Check "EDITPROD - kod i ilosc w Bazie"      ([string]$st.Baza.GetValue(3, 3) + "|" + [string]$st.Baza.GetValue(3, 4)) "2000001000007|2.25"
$r = T (Ep 3 "BANANY" "" "BANANY" "2.25" "kg" "5" "5.99")
Check "EDITPROD - usuniecie kodu"           $r.Reply ("OK" + $tab + "EDITED" + $tab + "Zapisano zmiany w: BANANY (kod)")
Check "EDITPROD - kod usuniety w Bazie"     ($null -eq $st.Baza.GetValue(3, 3)) $true
$r = T (Ep 3 "BANANY" "" "BANANY" "2.25" "kg" "0" "5.99")
Check "EDITPROD - zmiana VAT na 0"          $r.Reply ("OK" + $tab + "EDITED" + $tab + "Zapisano zmiany w: BANANY (VAT)")
Check "EDITPROD - VAT 0 w Bazie"            ([double]$st.Baza.GetValue(3, 6)) 0.0

# bledy
$before = $st.BazaWrites
Check "EDITPROD - kod zajety przez inny produkt" (T (Ep 3 "BANANY" "5900000000017" "BANANY" "2.25" "kg" "0" "5.99")).Reply ("ERR" + $tab + "Inny produkt ma już ten kod: SOKOŁÓW PARÓWKI.")
Check "EDITPROD - produkt zmienil sie w miedzyczasie" (T (Ep 3 "BANANY STARE" "" "BANANY" "2.25" "kg" "0" "5.99")).Reply ("ERR" + $tab + "Produkt w bazie zmienił się w międzyczasie. Wyszukaj go ponownie.")
Check "EDITPROD - pusty wiersz"              (T (Ep 50 "X" "" "X" "1" "szt." "5" "1")).Reply ("ERR" + $tab + "Tego produktu nie ma już w Bazie. Wyszukaj ponownie.")
Check "EDITPROD - zly numer wiersza"         (T (Ep 1 "X" "" "X" "1" "szt." "5" "1")).Reply ("ERR" + $tab + "Nieprawidłowy numer produktu.")
Check "EDITPROD - wiersz nie jest liczba"    (T "1234|EDITPROD|a`tb`t`tc`t1`tszt.`t5`t1").Reply ("ERR" + $tab + "Nieprawidłowy numer produktu.")
Check "EDITPROD - pusta nazwa"               (T (Ep 3 "BANANY" "" "" "2.25" "kg" "0" "5.99")).Reply ("ERR" + $tab + "Wpisz nazwę produktu.")
Check "EDITPROD - zly VAT"                   (T (Ep 3 "BANANY" "" "BANANY" "2.25" "kg" "7" "5.99")).Reply ("ERR" + $tab + "VAT musi wynosić 0%, 5%, 8% lub 23%.")
Check "EDITPROD - ulamek dla szt."           (T (Ep 2 "SOKOŁÓW PARÓWKI" "5900000000017" "SOKOŁÓW PARÓWKI" "2.5" "szt." "5" "4.5")).Reply ("ERR" + $tab + "Dla j.m. 'szt.' wpisz liczbę całkowitą (ułamki tylko dla kg, g, l, m).")
Check "EDITPROD - zla liczba pol"            (T "1234|EDITPROD|2`tX").Reply ("ERR" + $tab + "Nieprawidłowe dane produktu.")
Check "EDITPROD - cena nie jest liczba"      (T (Ep 3 "BANANY" "" "BANANY" "2.25" "kg" "0" "abc")).Reply ("ERR" + $tab + "Ilość, VAT i cena muszą być liczbami.")
Check "EDITPROD - bledy nie zmieniaja Bazy"  $st.BazaWrites $before

# liczby z wiecej niz 3 miejscami po przecinku: nietknieta cena/ilosc nie moze zostac zaokraglona w Bazie
$global:FakeXl = New-FakeExcel
$st = $global:FakeXl.State
$st.Baza.SetValue(1.23456, 3, 4)
$st.Baza.SetValue(5.9876, 3, 7)
Check "GETPROD - liczby zaokraglone do 3 miejsc" (T "1234|GETPROD|3").Reply ("OK" + $tab + "PRODUCT" + $tab + "3" + $tab + "" + $tab + "BANANY" + $tab + "1.235" + $tab + "kg" + $tab + "5.988" + $tab + "5%")
$r = T (Ep 3 "BANANY" "" "BANANY ZIELONE" "1.235" "kg" "5" "5.988")
Check "EDITPROD - sama nazwa przy dlugich liczbach" $r.Reply ("OK" + $tab + "EDITED" + $tab + "Zapisano zmiany w: BANANY ZIELONE (nazwa)")
Check "EDITPROD - zapisano tylko nazwe" $st.BazaWrites 1
Check "EDITPROD - cena i ilosc nie zaokraglone" ([string]([double]$st.Baza.GetValue(3, 4)) + "|" + [string]([double]$st.Baza.GetValue(3, 7))) "1.23456|5.9876"
$r = T (Ep 3 "BANANY ZIELONE" "" "BANANY ZIELONE" "1.235" "kg" "5" "6")
Check "EDITPROD - prawdziwa zmiana ceny przy dlugich liczbach" $r.Reply ("OK" + $tab + "EDITED" + $tab + "Zapisano zmiany w: BANANY ZIELONE (cena)")
Check "EDITPROD - nowa cena w Bazie" ([double]$st.Baza.GetValue(3, 7)) 6.0
Check "EDITPROD - ilosc dalej nie zaokraglona" ([double]$st.Baza.GetValue(3, 4)) 1.23456

# kod z literami: duplikat bez rozrozniania wielkosci liter (Excel tak samo go liczy)
$st.Baza.SetValue("TEST A", 60, 2); $st.Baza.SetValue("abc-1", 60, 3); $st.Baza.SetValue(1.0, 60, 4)
$st.Baza.SetValue("TEST B", 61, 2); $st.Baza.SetValue(1.0, 61, 4)
$w = $st.BazaWrites
Check "EDITPROD - kod zajety (inna wielkosc liter)" (T (Ep 61 "TEST B" "ABC-1" "TEST B" "1" "szt." "5" "1")).Reply ("ERR" + $tab + "Inny produkt ma już ten kod: TEST A.")
Check "EDITPROD - odrzucony duplikat nic nie zapisal" $st.BazaWrites $w

# autozapis nie moze blokowac edycji (makra wylaczone)
$global:FakeXl = New-FakeExcel
$global:FakeXl.State.MacroMissing = $true
Check "EDITPROD przy wylaczonych makrach (bez autozapisu) - nadal zapisuje" (T (Ep 2 "SOKOŁÓW PARÓWKI" "5900000000017" "SOKOŁÓW PARÓWKI" "25" "szt." "5" "9")).Reply ("OK" + $tab + "EDITED" + $tab + "Zapisano zmiany w: SOKOŁÓW PARÓWKI (cena)")
Check "EDITPROD przy wylaczonych makrach - cena w Bazie" ([double]$global:FakeXl.State.Baza.GetValue(2, 7)) 9.0
$global:FakeXl = New-FakeExcel
$global:FakeXl.State.BusyHr = -2147418111
Check "EDITPROD gdy Excel zajety"            (T (Ep 2 "SOKOŁÓW PARÓWKI" "5900000000017" "SOKOŁÓW PARÓWKI" "25" "szt." "5" "9")).Reply ("BUSY" + $tab + "EXCEL")
$global:FakeXl = $null
Check "EDITPROD bez Excela"                  (T (Ep 2 "X" "" "X" "1" "szt." "5" "1")).Reply ("ERR" + $tab + "Odbiornik nie widzi otwartego Excela.")

# --- 6e. v3.3: lista produktow dla telefonu, wybor z weryfikacja nazwy, przypisanie kodu, zerowanie stanow ---
$global:FakeXl = New-FakeExcel
$st = $global:FakeXl.State
$st.Baza.SetValue("000123", 2, 9)
$st.Baza.SetValue("parowki cienkie, hot-dog", 2, 10)
$r = T "1234|LISTALL|"
$f = $r.Reply.Split("`t")
Check "LISTALL - naglowek (od wiersza, nastepny, ile)"  ($f[0..4] -join "|") "OK|PLIST|2|0|7"
Check "LISTALL - produkt z symbolem i slowami"          ($f[5..13] -join "|") "2|5900000000017|SOKOŁÓW PARÓWKI|25|szt.|4.5|5%|000123|parowki cienkie, hot-dog"
Check "LISTALL - produkt bez kodu i symbolu"            ($f[14..22] -join "|") "3||BANANY|1.5|kg|5.99|5%||"
Check "LISTALL - kod zapisany jako liczba"              ($f[32..40] -join "|") "5|5901234123457|MLEKO|3|l|3.2|8%||"
Check "LISTALL - VAT zapisany jako tekst"               ($f[41..49] -join "|") "6|5900000000024|CHLEB|7|szt.|4|5%||"
Check "LISTALL - liczba pol (5 + 7 x 9)"                $f.Count 68
$st.Baza.SetValue("DZIWNA`tNAZWA|X  ", 9, 2); $st.Baza.SetValue(1.0, 9, 4)
$f = (T "1234|LISTALL|").Reply.Split("`t")
Check "LISTALL - tabulator i | w nazwie zamienione na spacje" $f[5 + 7 * 9 + 2] "DZIWNA NAZWA X"
$st.Baza.SetValue($null, 9, 2); $st.Baza.SetValue($null, 9, 4)

$LiczbaWPorcji = 3
$f = (T "1234|LISTALL|2").Reply.Split("`t")
Check "LISTALL porcja 1 (wiersze 2-4)"    ($f[0..4] -join "|") "OK|PLIST|2|5|3"
$f = (T "1234|LISTALL|5").Reply.Split("`t")
Check "LISTALL porcja 2 (wiersze 5-7)"    ($f[0..4] -join "|") "OK|PLIST|5|8|3"
$f = (T "1234|LISTALL|8").Reply.Split("`t")
Check "LISTALL ostatnia porcja"           ($f[0..4] -join "|") "OK|PLIST|8|0|1"
$f = (T "1234|LISTALL|9").Reply.Split("`t")
Check "LISTALL za koncem listy"           ($f[0..4] -join "|") "OK|PLIST|9|0|0"
$LiczbaWPorcji = 500
Check "LISTALL - zly numer wiersza"       (T "1234|LISTALL|abc").Reply ("ERR" + $tab + "Nieprawidłowy numer wiersza.")
$global:FakeXl.State.BusyOnBaza = $true
Check "LISTALL - Excel zajety"            (T "1234|LISTALL|").Reply ("BUSY" + $tab + "EXCEL")
$global:FakeXl = $null
Check "LISTALL bez Excela"                (T "1234|LISTALL|").Reply ("ERR" + $tab + "Odbiornik nie widzi otwartego Excela.")

# SELECT z nazwa: poprawna nazwa przechodzi, zmieniona = STALE i B3 nietkniete
$global:FakeXl = New-FakeExcel
$st = $global:FakeXl.State
$r = T "1234|SELECT|3`tBANANY"
Check "SELECT z nazwa - odpowiedz"          $r.Reply ("OK" + $tab + "FOUND" + $tab + "ADD" + $tab + "BANANY" + $tab + "1.5" + $tab + "kg" + $tab + "5.99" + $tab + "5%" + $tab + "3" + $tab + "")
Check "SELECT z nazwa - B3 z numerem wiersza" $st.Cells["Skanowanie!B3"] "BANANY (#3)"
$global:FakeXl = New-FakeExcel
$st = $global:FakeXl.State
$r = T "1234|SELECT|3`tBANANY STARE"
Check "SELECT z inna nazwa - STALE"         $r.Reply ("OK" + $tab + "STALE" + $tab + "Produkt w bazie zmienił się w międzyczasie. Odświeżam listę.")
Check "SELECT z inna nazwa - B3 puste"      ($null -eq $st.Cells["Skanowanie!B3"]) $true
Check "SELECT z inna wielkoscia liter - STALE" (T "1234|SELECT|3`tbanany").Reply ("OK" + $tab + "STALE" + $tab + "Produkt w bazie zmienił się w międzyczasie. Odświeżam listę.")
$st.Baza.SetValue("MLEKO ŚWIEŻE", 5, 2)
Check "SELECT - produkt przemianowany na komputerze" (T "1234|SELECT|5`tMLEKO").Reply ("OK" + $tab + "STALE" + $tab + "Produkt w bazie zmienił się w międzyczasie. Odświeżam listę.")
Check "SELECT - nowa nazwa przechodzi"      ((T "1234|SELECT|5`tMLEKO ŚWIEŻE").Reply.StartsWith("OK" + $tab + "FOUND")) $true

# ASSIGNCODE
function global:AsgCode($row, $name, $code) { return ("1234|ASSIGNCODE|" + $row + "`t" + $name + "`t" + $code) }
$global:FakeXl = New-FakeExcel
$st = $global:FakeXl.State
$r = T (AsgCode 3 "BANANY" "2000001000007")
Check "ASSIGNCODE - odpowiedz"              $r.Reply ("OK" + $tab + "ASSIGNED" + $tab + "Przypisano kod 2000001000007 do: BANANY")
Check "ASSIGNCODE - kod w Bazie (tekst)"    ([string]$st.Baza.GetValue(3, 3)) "2000001000007"
Check "ASSIGNCODE - autozapis"              $st.AutoSaves 1
Check "ASSIGNCODE - skan znajduje produkt"  ((T "1234|SCAN|2000001000007").Reply.StartsWith("OK" + $tab + "FOUND" + $tab + "ADD" + $tab + "BANANY")) $true
Check "ASSIGNCODE - ten sam kod drugi raz"  (T (AsgCode 3 "BANANY" "2000001000007")).Reply ("OK" + $tab + "ASSIGNED" + $tab + "Produkt już ma ten kod: BANANY")
$w = $st.BazaWrites
Check "ASSIGNCODE - produkt ma juz kod, a plik nie ma kolumny K (stary skoroszyt)" (T (AsgCode 3 "BANANY" "2000001000014")).Reply ("ERR" + $tab + "Ten produkt ma już kod (2000001000007), a ten plik Excela nie ma kolumny Kody dodatkowe (K). Użyj skoroszytu Szablon_magazyn_skaner_v22 (lub nowszego) albo zmień kod przez Edytuj.")
Check "ASSIGNCODE - kod innego produktu"    (T (AsgCode 7 "SER GOUDA" "5900000000017")).Reply ("ERR" + $tab + "Ten kod ma już inny produkt: SOKOŁÓW PARÓWKI.")
Check "ASSIGNCODE - UPC-A 12 cyfr = EAN z zerem innego produktu" (T (AsgCode 7 "SER GOUDA" "123456789012")).Reply ("ERR" + $tab + "Ten kod ma już inny produkt: SER ŻÓŁTY.")
$st.Baza.SetValue("036000291452", 8, 3)
Check "ASSIGNCODE - EAN z zerem = UPC-A innego produktu" (T (AsgCode 7 "SER GOUDA" "0036000291452")).Reply ("ERR" + $tab + "Ten kod ma już inny produkt: +PROMOCJA KAWA.")
$st.Baza.SetValue("abc-1", 8, 3)
Check "ASSIGNCODE - kod zajety (inna wielkosc liter)" (T (AsgCode 7 "SER GOUDA" "ABC-1")).Reply ("ERR" + $tab + "Ten kod ma już inny produkt: +PROMOCJA KAWA.")
Check "ASSIGNCODE - nazwa zmieniona (STALE)" (T (AsgCode 7 "SER STARY" "5900000009999")).Reply ("OK" + $tab + "STALE" + $tab + "Produkt w bazie zmienił się w międzyczasie. Odświeżam listę.")
Check "ASSIGNCODE - pusty wiersz (STALE)"   (T (AsgCode 50 "X" "5900000009999")).Reply ("OK" + $tab + "STALE" + $tab + "Tego produktu nie ma już w Bazie. Odświeżam listę.")
Check "ASSIGNCODE - niedozwolone znaki w kodzie" (T (AsgCode 7 "SER GOUDA" "12+3")).Reply ("ERR" + $tab + "Kod zawiera niedozwolone znaki.")
Check "ASSIGNCODE - pusty kod"              (T (AsgCode 7 "SER GOUDA" "")).Reply ("ERR" + $tab + "Kod zawiera niedozwolone znaki.")
Check "ASSIGNCODE - zly numer wiersza"      (T (AsgCode 1 "X" "5900000009999")).Reply ("ERR" + $tab + "Nieprawidłowy numer produktu.")
Check "ASSIGNCODE - wiersz nie jest liczba" (T (AsgCode "a" "X" "5900000009999")).Reply ("ERR" + $tab + "Nieprawidłowy numer produktu.")
Check "ASSIGNCODE - zla liczba pol"         (T "1234|ASSIGNCODE|7`tX").Reply ("ERR" + $tab + "Nieprawidłowe dane.")
Check "ASSIGNCODE - bledy nie zmieniaja Bazy" $st.BazaWrites $w
Check "ASSIGNCODE - kod produktu bez kodu pozostaje pusty po bledach" ($null -eq $st.Baza.GetValue(7, 3)) $true
$global:FakeXl.State.BusyHr = -2147418111
Check "ASSIGNCODE - Excel zajety"           (T (AsgCode 7 "SER GOUDA" "5900000009999")).Reply ("BUSY" + $tab + "EXCEL")
$global:FakeXl = $null
Check "ASSIGNCODE bez Excela"               (T (AsgCode 7 "SER GOUDA" "5900000009999")).Reply ("ERR" + $tab + "Odbiornik nie widzi otwartego Excela.")
# makra wylaczone - przypisanie i tak dziala (autozapis pomijany)
$global:FakeXl = New-FakeExcel
$global:FakeXl.State.MacroMissing = $true
Check "ASSIGNCODE - makra wylaczone"        (T (AsgCode 7 "SER GOUDA" "5900000009999")).Reply ("OK" + $tab + "ASSIGNED" + $tab + "Przypisano kod 5900000009999 do: SER GOUDA")
Check "ASSIGNCODE - makra wylaczone - kod zapisany" ([string]$global:FakeXl.State.Baza.GetValue(7, 3)) "5900000009999"

# --- 6f. v3.4: kilka kodow kreskowych na produkt (kolumna K "Kody dodatkowe", skoroszyt v22, makra z TelefonWersja = 3) ---
function global:New-FakeExcelK {
    $x = New-FakeExcel
    $x.State.Baza.SetValue("Kody dodatkowe", 1, 11)
    $x.State.MacroVersion = 3
    $x.State.Baza.SetValue("5900000000101;5900000000102", 2, 11)   # SOKOŁÓW PARÓWKI: kod glowny + 2 dodatkowe
    $x.State.Baza.SetValue("2000000000015", 3, 11)                  # BANANY: tylko kod dodatkowy (C puste)
    $x.State.Baza.SetValue("123456789999", 6, 11)                   # CHLEB: dodatkowy 12-cyfrowy (UPC-A)
    return $x
}
$global:FakeXl = New-FakeExcelK
$st = $global:FakeXl.State
Check "PING FULL - makra v22 (wersja 3), protokol 8" (T "1234|PING|FULL").Reply ("OK" + $tab + "PING" + $tab + "COM" + $tab + "ADD" + $tab + "8" + $tab + "3" + $tab + "1" + $tab + "" + $tab + "0")
$r = T "1234|SCAN|5900000000102"
Check "SCAN kodem dodatkowym - odpowiedz (kod glowny w odpowiedzi)" $r.Reply ("OK" + $tab + "FOUND" + $tab + "ADD" + $tab + "SOKOŁÓW PARÓWKI" + $tab + "25" + $tab + "szt." + $tab + "4.5" + $tab + "5%" + $tab + "2" + $tab + "5900000000017")
Check "SCAN kodem dodatkowym - do Excela trafia kod glowny" $r.Tekst "5900000000017{ENTER}"
$r = T "1234|SCAN|5900000000017"
Check "SCAN kodem glownym nadal dziala" ($r.Reply.StartsWith("OK" + $tab + "FOUND" + $tab + "ADD" + $tab + "SOKOŁÓW PARÓWKI")) $true
$r = T "1234|SCAN|2000000000015"
Check "SCAN produktu majacego tylko kod dodatkowy - odpowiedz" $r.Reply ("OK" + $tab + "FOUND" + $tab + "ADD" + $tab + "BANANY" + $tab + "1.5" + $tab + "kg" + $tab + "5.99" + $tab + "5%" + $tab + "3" + $tab + "")
Check "SCAN produktu majacego tylko kod dodatkowy - do Excela trafia zeskanowany kod" $r.Tekst "2000000000015{ENTER}"
$r = T "1234|SCAN|5900000000999"
Check "SCAN nieznany kod przy kolumnie K" $r.Reply ("OK" + $tab + "NOTFOUND" + $tab + "ADD")
$r = T "1234|SCAN|5900000000"
Check "SCAN - fragment kodu dodatkowego nie pasuje" $r.Reply ("OK" + $tab + "NOTFOUND" + $tab + "ADD")
$r = T "1234|SCAN|0123456789999"
Check "SCAN - wariant EAN z zerem kodu dodatkowego UPC-A" ($r.Reply.StartsWith("OK" + $tab + "FOUND" + $tab + "ADD" + $tab + "CHLEB")) $true
# wybor z listy i ilosc po kodzie dodatkowym
$r = T "1234|SELECT|3`tBANANY"
Check "SELECT produktu z samym kodem dodatkowym" ($r.Reply.StartsWith("OK" + $tab + "FOUND" + $tab + "ADD" + $tab + "BANANY")) $true
$global:FakeXl = New-FakeExcelK
$st = $global:FakeXl.State
$null = T "1234|SCAN|2000000000015"
$st.Cells["Skanowanie!B3"] = "2000000000015"; $st.OnB3("Skanowanie", "2000000000015")
Check "kod dodatkowy wpisany w Excela przechodzi do pola Ilosc" ("" + $st.Row + "," + $st.Col) "3,3"
$r = T "1234|QTY|2"
Check "QTY po kodzie dodatkowym - odpowiedz" $r.Reply ("OK" + $tab + "DONE" + $tab + "Dodano 2 szt. do: BANANY (bylo 1.5, jest 3.5)")

# skoroszyt bez naglowka K (stary plik) - kolumna K jest ignorowana
$global:FakeXl = New-FakeExcelK
$global:FakeXl.State.Baza.SetValue($null, 1, 11)
$r = T "1234|SCAN|5900000000102"
Check "SCAN - bez naglowka 'Kody dodatkowe' kolumna K jest ignorowana" $r.Reply ("OK" + $tab + "NOTFOUND" + $tab + "ADD")

# LISTALL z kodami dodatkowymi (telefon prosi o protokol 8: "wiersz<tab>8")
$global:FakeXl = New-FakeExcelK
$st = $global:FakeXl.State
$f = (T "1234|LISTALL|2`t8").Reply.Split("`t")
Check "LISTALL v8 - naglowek"                       ($f[0..4] -join "|") "OK|PLIST|2|0|7"
Check "LISTALL v8 - produkt z dwoma kodami dodatkowymi (10. pole)" ($f[5..14] -join "|") "2|5900000000017|SOKOŁÓW PARÓWKI|25|szt.|4.5|5%|||5900000000101;5900000000102"
Check "LISTALL v8 - produkt tylko z kodem dodatkowym"  ($f[15..24] -join "|") "3||BANANY|1.5|kg|5.99|5%|||2000000000015"
Check "LISTALL v8 - produkt bez kodow dodatkowych"     ($f[25..34] -join "|") "4|0123456789012|SER ŻÓŁTY|10|szt.|12.5|23%|||"
Check "LISTALL v8 - liczba pol (5 + 7 x 10)"           $f.Count 75
$f = (T "1234|LISTALL|2").Reply.Split("`t")
Check "LISTALL bez '8' (stara aplikacja) - nadal 9 pol na produkt" $f.Count 68
$f = (T "1234|LISTALL|").Reply.Split("`t")
Check "LISTALL bez payloadu - nadal 9 pol na produkt" $f.Count 68
Check "LISTALL v8 - zly numer wiersza"              (T "1234|LISTALL|x`t8").Reply ("ERR" + $tab + "Nieprawidłowy numer wiersza.")
$LiczbaWPorcji = 3
$f = (T "1234|LISTALL|5`t8").Reply.Split("`t")
Check "LISTALL v8 - porcja (wiersze 5-7)"           ($f[0..4] -join "|") "OK|PLIST|5|8|3"
Check "LISTALL v8 - porcja: pierwszy produkt (MLEKO)" ($f[5..14] -join "|") "5|5901234123457|MLEKO|3|l|3.2|8%|||"
$LiczbaWPorcji = 500
$global:FakeXl = New-FakeExcel
$f = (T "1234|LISTALL|2`t8").Reply.Split("`t")
Check "LISTALL v8 w pliku bez kolumny K - 10. pole puste" ($f[5..14] -join "|") "2|5900000000017|SOKOŁÓW PARÓWKI|25|szt.|4.5|5%|||"
Check "LISTALL v8 w pliku bez kolumny K - liczba pol"     $f.Count 75

# ASSIGNCODE: drugi kod do produktu, ktory juz ma kod
$global:FakeXl = New-FakeExcelK
$st = $global:FakeXl.State
$r = T (AsgCode 4 "SER ŻÓŁTY" "5909990000011")
Check "ASSIGNCODE - produkt z kodem: kod trafia do kolumny K" $r.Reply ("OK" + $tab + "ASSIGNED" + $tab + "Dodano kod dodatkowy 5909990000011 do: SER ŻÓŁTY")
Check "ASSIGNCODE - K po dopisaniu"                ([string]$st.Baza.GetValue(4, 11)) "5909990000011"
Check "ASSIGNCODE - kod glowny bez zmian"           ([string]$st.Baza.GetValue(4, 3)) "0123456789012"
Check "ASSIGNCODE - autozapis po dopisaniu kodu"    $st.AutoSaves 1
$r = T (AsgCode 4 "SER ŻÓŁTY" "5909990000028")
Check "ASSIGNCODE - trzeci kod: dopisany po sredniku" ([string]$st.Baza.GetValue(4, 11)) "5909990000011;5909990000028"
Check "ASSIGNCODE - skan nowym kodem dodatkowym znajduje produkt" ((T "1234|SCAN|5909990000028").Reply.StartsWith("OK" + $tab + "FOUND" + $tab + "ADD" + $tab + "SER ŻÓŁTY")) $true
Check "ASSIGNCODE - ten sam kod dodatkowy drugi raz" (T (AsgCode 4 "SER ŻÓŁTY" "5909990000011")).Reply ("OK" + $tab + "ASSIGNED" + $tab + "Produkt już ma ten kod: SER ŻÓŁTY")
Check "ASSIGNCODE - kod glowny jako nowy kod"        (T (AsgCode 4 "SER ŻÓŁTY" "0123456789012")).Reply ("OK" + $tab + "ASSIGNED" + $tab + "Produkt już ma ten kod: SER ŻÓŁTY")
$w = $st.BazaWrites
Check "ASSIGNCODE - kod dodatkowy innego produktu"  (T (AsgCode 4 "SER ŻÓŁTY" "5900000000101")).Reply ("ERR" + $tab + "Ten kod ma już inny produkt: SOKOŁÓW PARÓWKI.")
Check "ASSIGNCODE - kod glowny innego produktu"     (T (AsgCode 4 "SER ŻÓŁTY" "5901234123457")).Reply ("ERR" + $tab + "Ten kod ma już inny produkt: MLEKO.")
Check "ASSIGNCODE - EAN z zerem = UPC-A dodatkowy innego produktu" (T (AsgCode 4 "SER ŻÓŁTY" "0123456789999")).Reply ("ERR" + $tab + "Ten kod ma już inny produkt: CHLEB.")
$st.Baza.SetValue(5909990000099.0, 7, 11)
$w = $st.BazaWrites
Check "ASSIGNCODE - kod dodatkowy innego produktu zapisany w K jako liczba" (T (AsgCode 4 "SER ŻÓŁTY" "5909990000099")).Reply ("ERR" + $tab + "Ten kod ma już inny produkt: SER GOUDA.")
Check "ASSIGNCODE - bledy nie zmieniaja Bazy (K)"   $st.BazaWrites $w
$r = T (AsgCode 3 "BANANY" "2000000000022")
Check "ASSIGNCODE - produkt tylko z kodem dodatkowym: kolejny do K" $r.Reply ("OK" + $tab + "ASSIGNED" + $tab + "Dodano kod dodatkowy 2000000000022 do: BANANY")
Check "ASSIGNCODE - produkt tylko z kodem dodatkowym: K"            ([string]$st.Baza.GetValue(3, 11)) "2000000000015;2000000000022"
Check "ASSIGNCODE - produkt tylko z kodem dodatkowym: C nadal puste" ($null -eq $st.Baza.GetValue(3, 3)) $true
$global:FakeXl = New-FakeExcelK
$st = $global:FakeXl.State
$r = T (AsgCode 7 "SER GOUDA" "5900000009999")
Check "ASSIGNCODE - produkt bez zadnego kodu: kod glowny (C), jak dawniej" $r.Reply ("OK" + $tab + "ASSIGNED" + $tab + "Przypisano kod 5900000009999 do: SER GOUDA")
Check "ASSIGNCODE - produkt bez kodu: C zapisane, K puste" ([string]$st.Baza.GetValue(7, 3) + "|" + ($null -eq $st.Baza.GetValue(7, 11))) "5900000009999|True"
$st.Baza.SetValue("1;2;3;4;5;6;7;8;9;10", 2, 11)
$w = $st.BazaWrites
Check "ASSIGNCODE - limit 10 kodow dodatkowych" (T (AsgCode 2 "SOKOŁÓW PARÓWKI" "5900000000555")).Reply ("ERR" + $tab + "Ten produkt ma już 10 kodów dodatkowych (maksimum). Usuń niepotrzebne w kolumnie K w Excelu.")
Check "ASSIGNCODE - limit: baza bez zmian" $st.BazaWrites $w
# makra wylaczone - dopisanie kodu dodatkowego i tak dziala
$global:FakeXl = New-FakeExcelK
$global:FakeXl.State.MacroMissing = $true
Check "ASSIGNCODE - makra wylaczone: kod dodatkowy" (T (AsgCode 4 "SER ŻÓŁTY" "5909990000011")).Reply ("OK" + $tab + "ASSIGNED" + $tab + "Dodano kod dodatkowy 5909990000011 do: SER ŻÓŁTY")
Check "ASSIGNCODE - makra wylaczone: K" ([string]$global:FakeXl.State.Baza.GetValue(4, 11)) "5909990000011"
$global:FakeXl = New-FakeExcelK
$global:FakeXl.State.BusyHr = -2147418111
Check "ASSIGNCODE - kod dodatkowy, Excel zajety" (T (AsgCode 4 "SER ŻÓŁTY" "5909990000011")).Reply ("BUSY" + $tab + "EXCEL")

# EDITPROD i ADDPROD: kod nie moze byc kodem dodatkowym innego produktu
$global:FakeXl = New-FakeExcelK
$st = $global:FakeXl.State
Check "EDITPROD - nowy kod = kod dodatkowy innego produktu" (T (Ep 4 "SER ŻÓŁTY" "5900000000102" "SER ŻÓŁTY" "10" "szt." "23" "12.5")).Reply ("ERR" + $tab + "Inny produkt ma już ten kod: SOKOŁÓW PARÓWKI.")
Check "EDITPROD - nowy kod = wlasny kod dodatkowy" (T (Ep 2 "SOKOŁÓW PARÓWKI" "5900000000101" "SOKOŁÓW PARÓWKI" "25" "szt." "5" "4.5")).Reply ("ERR" + $tab + "Ten kod jest już kodem dodatkowym tego produktu. Usuń go najpierw z kolumny K (Kody dodatkowe) w Excelu.")
Check "EDITPROD - zmiana ceny nie rusza kodow dodatkowych" ((T (Ep 2 "SOKOŁÓW PARÓWKI" "5900000000017" "SOKOŁÓW PARÓWKI" "25" "szt." "5" "9")).Reply.StartsWith("OK" + $tab + "EDITED")) $true
Check "EDITPROD - K bez zmian" ([string]$st.Baza.GetValue(2, 11)) "5900000000101;5900000000102"
Check "ADDPROD - kod = kod dodatkowy innego produktu" (T (Np "2000000000015" "INNY PRODUKT" "1" "szt." "5" "1")).Reply ("ERR" + $tab + "Produkt o tym kodzie już istnieje w bazie: BANANY.")

# ZEROINFO / ZEROALL
$global:FakeXl = New-FakeExcel
$st = $global:FakeXl.State
$st.Baza.SetValue(2.0, 3, 4)
Check "ZEROINFO - liczba pozycji i wartosc" (T "1234|ZEROINFO|").Reply ("OK" + $tab + "ZEROINFO" + $tab + "7" + $tab + "486.68")
$st.Baza.SetValue($null, 4, 4); $st.Baza.SetValue(0.0, 5, 4)
Check "ZEROINFO - pusty stan i 0 nie liczone" (T "1234|ZEROINFO|").Reply ("OK" + $tab + "ZEROINFO" + $tab + "5" + $tab + "352.08")
$global:FakeXl = New-FakeExcel
$st = $global:FakeXl.State
Check "ZEROALL - brak potwierdzenia"        (T "1234|ZEROALL|").Reply ("ERR" + $tab + "Brak potwierdzenia.")
Check "ZEROALL - potwierdzenie nie jest liczba" (T "1234|ZEROALL|tak").Reply ("ERR" + $tab + "Brak potwierdzenia.")
Check "ZEROALL - zmienily sie stany od pytania" (T "1234|ZEROALL|5").Reply ("ERR" + $tab + "Stany zmieniły się od chwili pytania (teraz 7 pozycji). Nic nie zerowałem - spróbuj jeszcze raz.")
Check "ZEROALL - nic nie zerowano"          ("" + $st.ZeroCalls + "," + [string]$st.Baza.GetValue(2, 4)) "0,25"
$st.MacroVersion = 1
Check "ZEROALL - stare makra"               (T "1234|ZEROALL|7").Reply ("ERR" + $tab + "Makra w otwartym pliku są za stare do zerowania stanów. Użyj pliku Szablon_magazyn_skaner_v16 (lub nowszego).")
$st.MacroVersion = 2; $st.TelefonMissing = $true
Check "ZEROALL - brak makr telefonu"        (T "1234|ZEROALL|7").Reply ("ERR" + $tab + "Makra w otwartym pliku są za stare do zerowania stanów. Użyj pliku Szablon_magazyn_skaner_v16 (lub nowszego).")
$st.TelefonMissing = $false; $st.ZeroFails = $true
Check "ZEROALL - kopia zapasowa nie powiodla sie" (T "1234|ZEROALL|7").Reply ("ERR" + $tab + "Nie udalo sie zapisac kopii zapasowej - stany NIE zostaly wyzerowane.")
Check "ZEROALL - po bledzie stany nietkniete" ([string]$st.Baza.GetValue(2, 4)) "25"
$st.ZeroFails = $false
$r = T "1234|ZEROALL|7"
Check "ZEROALL - odpowiedz"                 $r.Reply ("OK" + $tab + "ZEROED" + $tab + "Wyzerowano stany (7 produktow). Kopia: C:\kopie\magazyn_przed_zerowaniem.xlsm")
Check "ZEROALL - stany wyzerowane, nazwy i ceny zostaja" ((2..8 | ForEach-Object { [string]($null -eq $st.Baza.GetValue($_, 4)) }) -join ",") "True,True,True,True,True,True,True"
Check "ZEROALL - nazwy i ceny zostaja"      ([string]$st.Baza.GetValue(2, 2) + "|" + [string]$st.Baza.GetValue(2, 7)) "SOKOŁÓW PARÓWKI|4.5"
Check "ZEROINFO po zerowaniu"               (T "1234|ZEROINFO|").Reply ("OK" + $tab + "ZEROINFO" + $tab + "0" + $tab + "0.00")
$global:FakeXl = New-FakeExcel
$global:FakeXl.State.BusyOnRun = $true
Check "ZEROALL - Excel zajety przy makrze"  (T "1234|ZEROALL|7").Reply ("BUSY" + $tab + "EXCEL")
$global:FakeXl = $null
Check "ZEROALL bez Excela"                  (T "1234|ZEROALL|7").Reply ("ERR" + $tab + "Odbiornik nie widzi otwartego Excela.")
Check "ZEROINFO bez Excela"                 (T "1234|ZEROINFO|").Reply ("ERR" + $tab + "Odbiornik nie widzi otwartego Excela.")

# --- 6f. v3.3.1: czytanie tylko potrzebnych komorek, szukanie kodu, ponawianie przy zajetym Excelu, czasy ---
function global:New-Col($n, $rows) {
    $a = [Array]::CreateInstance([object], [int[]]@($n, 1), [int[]]@(1, 1))
    foreach ($k in $rows.Keys) { $a.SetValue($rows[$k], [int]$k, 1) }
    return ,$a
}
$col = New-Col 5 @{ 1 = "KOD"; 2 = "  5900000000017 "; 4 = 5901234123457.0; 5 = "ABC" }
Check "FindCode - tekst ze spacjami"            ([SkanerWin32]::FindCode($col, [string[]]@("5900000000017"))) 2
Check "FindCode - kod zapisany jako liczba"     ([SkanerWin32]::FindCode($col, [string[]]@("5901234123457"))) 4
Check "FindCode - pomija naglowek (wiersz 1)"   ([SkanerWin32]::FindCode($col, [string[]]@("KOD"))) 0
Check "FindCode - rozroznia wielkosc liter"     ([SkanerWin32]::FindCode($col, [string[]]@("abc"))) 0
Check "FindCode - wielkie litery"               ([SkanerWin32]::FindCode($col, [string[]]@("ABC"))) 5
Check "FindCode - kilku kandydatow"             ([SkanerWin32]::FindCode($col, [string[]]@("0000", "ABC"))) 5
Check "FindCode - brak"                         ([SkanerWin32]::FindCode($col, [string[]]@("123"))) 0
Check "LastNonEmpty - ostatni wiersz z danymi"  ([SkanerWin32]::LastNonEmpty($col)) 5
$col.SetValue($null, 5, 1)
Check "LastNonEmpty - po usunieciu ostatniego"  ([SkanerWin32]::LastNonEmpty($col)) 4
$col2 = New-Col 3 @{ 1 = "NAZWA" }
Check "LastNonEmpty - tylko naglowek"           ([SkanerWin32]::LastNonEmpty($col2)) 1

$global:FakeXl = New-FakeExcel
$st = $global:FakeXl.State
$st.CellsRead = 0
$r = T "1234|SCAN|$code"
Check "SCAN - nadal znaleziony"                 $r.Reply.StartsWith("OK" + $tab + "FOUND" + $tab + "ADD" + $tab + "SOKOŁÓW PARÓWKI") $true
Check "SCAN - odczyt: kolumna kodow + jeden wiersz (3000 + 10 komorek; szybka sciezka: 0 - czyta makro)" $st.CellsRead ($(if ($global:FastMode) { 0 } else { 3010 }))
$st.CellsRead = 0
$r = T "1234|SCAN|9999999999999"
Check "SCAN nieznany kod - odczyt kolumny kodow + naglowka K (3000 + 1 komorka; szybka sciezka: 0)" $st.CellsRead ($(if ($global:FastMode) { 0 } else { 3001 }))
Check "SCAN nieznany kod - NOTFOUND"            $r.Reply ("OK" + $tab + "NOTFOUND" + $tab + "ADD")
$st.CellsRead = 0
$null = T "1234|SELECT|3`tBANANY"
Check "SELECT - odczyt jednego wiersza (10 komorek; szybka sciezka: 0)" $st.CellsRead ($(if ($global:FastMode) { 0 } else { 10 }))
$st.CellsRead = 0
$f = (T "1234|LISTALL|").Reply.Split("`t")
Check "LISTALL - odczyt kolumny nazw + porcji (3000 + 7 x 10)" $st.CellsRead 3070
Check "LISTALL - wynik jak dotad"               ($f[0..4] -join "|") "OK|PLIST|2|0|7"
Check "polecenie zwraca swoja nazwe (do pomiaru czasu)" (T "1234|SCAN|$code").Cmd "SCAN"

# Excel chwilowo zajety (np. zapisuje plik w tle): odbiornik czeka i odpowiada normalnie
$global:FakeXl = New-FakeExcel
$st = $global:FakeXl.State
$BusyWaitMs = 3000
$st.BusyTimes = 3
$sw = [System.Diagnostics.Stopwatch]::StartNew()
$r = T "1234|SCAN|$code"
$ms = $sw.ElapsedMilliseconds
Check "SCAN przy chwilowo zajetym Excelu - odpowiedz normalna" $r.Reply.StartsWith("OK" + $tab + "FOUND") $true
Check "SCAN przy chwilowo zajetym Excelu - odbiornik poczekal" ($ms -ge 250) $true
$BusyWaitMs = 400
$st.BusyTimes = 100000
$sw = [System.Diagnostics.Stopwatch]::StartNew()
$r = T "1234|SCAN|$code"
$ms = $sw.ElapsedMilliseconds
Check "SCAN - Excel zajety dluzej niz limit - BUSY EXCEL" $r.Reply ("BUSY" + $tab + "EXCEL")
Check "SCAN - czekal ok. limitu, nie w nieskonczonosc"   (($ms -ge 350) -and ($ms -lt 4000)) $true
Check "SCAN - nic nie wpisano po BUSY"                   ($null -eq $r.Tekst) $true
$BusyWaitMs = 3000
$sw = [System.Diagnostics.Stopwatch]::StartNew()
$r = T "1234|PING|"
$ms = $sw.ElapsedMilliseconds
Check "PING nie czeka na zajety Excel"                   ($ms -lt 1500) $true
$st.BusyTimes = 0
$BusyWaitMs = 0

# Po wpisaniu ilosci Excel bywa chwilowo zajety (dzwiek, zapis). Ilosc JEST juz w Bazie, wiec odpowiedz ma byc OK - nigdy BUSY
# (BUSY kazalby telefonowi powtorzyc operacje i ilosc zostalaby dopisana drugi raz).
$PoZapisieMs = 3000
$global:FakeXl = New-FakeExcel
$st = $global:FakeXl.State
$st.Cells["Skanowanie!B3"] = $code
$st.BusyAfterQty = 4
$r = T "1234|QTY|2"
Check "QTY - Excel zajety po wpisaniu ilosci: odpowiedz OK z potwierdzeniem" $r.Reply ("OK" + $tab + "DONE" + $tab + "Dodano 2 szt. do: SOKOŁÓW PARÓWKI (bylo 25, jest 27)")
Check "QTY - Excel zajety po wpisaniu ilosci: ilosc dopisana raz"          ([double]$st.Baza.GetValue(2, 4)) 27.0
$PoZapisieMs = 300
$global:FakeXl = New-FakeExcel
$st = $global:FakeXl.State
$st.Cells["Skanowanie!B3"] = $code
$st.BusyAfterQty = 100000
$r = T "1234|QTY|2"
if ($global:FastMode) {
    # szybka sciezka: makro robi zapis i odczyt potwierdzenia w jednym wywolaniu, wiec zajety Excel po zapisie nie ma jak przeszkodzic
    Check "QTY - Excel zajety bardzo dlugo po zapisie: nadal OK (nie BUSY)"    $r.Reply.StartsWith("OK" + $tab + "DONE" + $tab + "Dodano 2 szt. do: SOKOŁÓW PARÓWKI") $true
} else {
    Check "QTY - Excel zajety bardzo dlugo po zapisie: nadal OK (nie BUSY)"    $r.Reply.StartsWith("OK" + $tab + "DONE" + $tab + "Ilość wpisana do Excela") $true
}
Check "QTY - Excel zajety bardzo dlugo po zapisie: ilosc dopisana raz"     ([double]$st.Baza.GetValue(2, 4)) 27.0
$st.BusyTimes = 0
$st.BusyAfterQty = 0
$global:FakeXl = New-FakeExcel

# --- 6g. v3.3.2: zapis z telefonu (SAVE), stan zapisu w PING, dziennik operacji ---
$tmpFile = Join-Path $env:TEMP "skaner-test-zapis.xlsm"
Set-Content -LiteralPath $tmpFile -Value "x"
$last = [System.IO.File]::GetLastWriteTime($tmpFile).ToString("HH:mm:ss")
$global:FakeXl = New-FakeExcel
$st = $global:FakeXl.State
$st.FullName = $tmpFile
$st.Cells["Skanowanie!B3"] = $code
$r = T "1234|QTY|2"
Check "QTY - wpis do dziennika" $r.Log ("ILOSC   Dodano 2 szt. do: SOKOŁÓW PARÓWKI (bylo 25, jest 27)   [pole B3: " + $code + "]")
Check "PING po operacji - niezapisane, godzina zapisu pliku, 1 operacja" (T "1234|PING|").Reply ("OK" + $tab + "PING" + $tab + "COM" + $tab + "ADD" + $tab + "8" + $tab + "0" + $tab + "0" + $tab + $last + $tab + "1")
$st.Cells["Skanowanie!B3"] = $code
$null = T "1234|QTY|1"
Check "PING - druga operacja bez zapisu = 2"  (T "1234|PING|").Reply ("OK" + $tab + "PING" + $tab + "COM" + $tab + "ADD" + $tab + "8" + $tab + "0" + $tab + "0" + $tab + $last + $tab + "2")
$r = T "1234|SAVE|"
Check "SAVE - odpowiedz" $r.Reply ("OK" + $tab + "SAVED" + $tab + "Zapisano o 12:34:56 (zapis trwal 0,1 s)")
Check "SAVE - makro uruchomione raz" $st.SaveCalls 1
Check "SAVE - wpis do dziennika" $r.Log "ZAPIS   Zapisano o 12:34:56 (zapis trwal 0,1 s)"
Check "PING po zapisie - zapisane, 0 operacji" (T "1234|PING|").Reply ("OK" + $tab + "PING" + $tab + "COM" + $tab + "ADD" + $tab + "8" + $tab + "0" + $tab + "1" + $tab + $last + $tab + "0")
$st.SaveFails = $true
Check "SAVE - blad zapisu"      (T "1234|SAVE|").Reply ("ERR" + $tab + "Zapis nie powiodl sie (plik tylko do odczytu).")
$st.SaveFails = $false
$st.TelefonMissing = $true
Check "SAVE - stary plik bez makra" (T "1234|SAVE|").Reply ("ERR" + $tab + "Ten plik Excela nie ma funkcji zapisu z telefonu. Użyj skoroszytu Szablon_magazyn_skaner_v18 (lub nowszego).")
$st.TelefonMissing = $false
$st.BusyHr = -2147418111
Check "SAVE - Excel zajety"     (T "1234|SAVE|").Reply ("BUSY" + $tab + "EXCEL")
$global:FakeXl = $null
Check "SAVE bez Excela"         (T "1234|SAVE|").Reply ("ERR" + $tab + "Odbiornik nie widzi otwartego Excela.")
Remove-Item -LiteralPath $tmpFile -ErrorAction SilentlyContinue

# wpisy do dziennika dla pozostalych operacji
$global:FakeXl = New-FakeExcel
$r = T (Np "" "TEST DZIENNIKA" "2" "szt." "5" "1.5")
Check "ADDPROD - wpis do dziennika"  (($r.Log.StartsWith("NOWY PRODUKT   ")) -and ($r.Log.EndsWith("[kod=; nazwa=TEST DZIENNIKA; ilosc=2; j.m.=szt.; VAT=5%; cena=1.50]"))) $true
$r = T "1234|UNDO|"
Check "UNDO - wpis do dziennika"     ($r.Log -like "COFNIECIE   Cofnieto:*") $true

# funkcja dziennika: zapis do pliku, polskie znaki, pusty wpis pomijany, wylaczenie, blad zapisu nie przerywa pracy
$PlikDziennika = Join-Path $env:TEMP "skaner-test-dziennik.txt"
Remove-Item -LiteralPath $PlikDziennika -ErrorAction SilentlyContinue
Write-Dziennik "ILOSC   test wpisu ĄĘŚ"
Write-Dziennik ""
$txt = @(Get-Content -LiteralPath $PlikDziennika -Encoding UTF8)
Check "dziennik - jedna linia (pusty wpis pominiety)" $txt.Count 1
Check "dziennik - tresc i polskie znaki"            ($txt[0] -like "20??-??-?? ??:??:??  ILOSC   test wpisu ĄĘŚ") $true
$ZapisujDziennik = $false
Write-Dziennik "NIE POWINNO SIE ZAPISAC"
$ZapisujDziennik = $true
Check "dziennik - wylaczony nie zapisuje"           @(Get-Content -LiteralPath $PlikDziennika -Encoding UTF8).Count 1
Remove-Item -LiteralPath $PlikDziennika -ErrorAction SilentlyContinue
$PlikDziennika = Join-Path $env:TEMP "skaner-nie-ma-takiego-folderu\dziennik.txt"
Write-Dziennik "x"
Check "dziennik - blad zapisu nie przerywa pracy (ostrzezenie raz)" $script:DziennikOstrzezono $true
$global:FakeXl = New-FakeExcel

# --- 6h. v3.3.3: szybka sciezka (makra skoroszytu v20: TelefonStan/Wybierz/Tryb/Ilosc) i powrot do starej sciezki ---
# tryb: "fast" = atrapa ma makra v20; "old" = stary plik, odbiornik nie probuje szybkich makr; "missing" = stary plik, odbiornik probuje i odkrywa brak makr
function global:Use-Fast([string]$tryb) {
    $st = $global:FakeXl.State
    $script:FastWb = ""
    $script:UsedFast = $false
    if ($tryb -eq "fast") { $st.FastMacros = $true; $script:FastOffUntil = [DateTime]::MinValue }
    elseif ($tryb -eq "old") { $st.FastMacros = $false; $script:FastOffUntil = [DateTime]::MaxValue }
    else { $st.FastMacros = $false; $script:FastOffUntil = [DateTime]::MinValue }
}

# ParseRow: pola z makra -> tablica 2D indeksowana od 1 jak Range.Value2
$pf = [string[]]@("x", "", "n1.5", "sTekst", "n25", "?nieznane", "n1E-05")
$pv = [SkanerWin32]::ParseRow($pf, 1)
Check "ParseRow - dolna granica tablicy = 1"       ("" + $pv.GetLowerBound(0) + "," + $pv.GetLowerBound(1)) "1,1"
Check "ParseRow - 10 kolumn"                       $pv.GetUpperBound(1) 10
Check "ParseRow - puste pole = null"               ($null -eq $pv[1, 1]) $true
Check "ParseRow - liczba"                          ([double]$pv[1, 2]) 1.5
Check "ParseRow - tekst"                           ([string]$pv[1, 3]) "Tekst"
Check "ParseRow - liczba calkowita jako double"    ($pv[1, 4] -is [double]) $true
Check "ParseRow - pole bez znanej przedrostka = null" ($null -eq $pv[1, 5]) $true
Check "ParseRow - zapis wykladniczy"               ([double]$pv[1, 6]) 1E-05
Check "ParseRow - brakujace pola = null"          ($null -eq $pv[1, 10]) $true

# a) ta sama odpowiedz co stara sciezka, ale jedno wywolanie Excela z zewnatrz
$global:FakeXl = New-FakeExcel
$st = $global:FakeXl.State
Use-Fast "old"
$st.Checks = 0
$slow = T "1234|SCAN|$code"
$checksSlow = $st.Checks
Use-Fast "fast"
$st.Checks = 0; $st.RunCount = 0; $st.CellsRead = 0
$fastR = T "1234|SCAN|$code"
$checksFirst = $st.Checks
Check "szybka sciezka - SCAN: odpowiedz jak stara sciezka"   $fastR.Reply $slow.Reply
Check "szybka sciezka - SCAN: wpisanie jak stara sciezka"    $fastR.Tekst $slow.Tekst
Check "szybka sciezka - SCAN: jedno makro"                   $st.RunCount 1
Check "szybka sciezka - SCAN: makro TelefonStan"             $st.LastRun "'magazyn.xlsm'!TelefonStan"
Check "szybka sciezka - SCAN: Baza nie czytana z zewnatrz"   $st.CellsRead 0
Check "szybka sciezka - SCAN: mniej wywolan Excela niz stara sciezka" ($checksFirst -lt $checksSlow) $true
Check "szybka sciezka - znacznik uzycia (do pomiaru czasu)"  $script:UsedFast $true
Check "szybka sciezka - nazwa skoroszytu zapamietana"        $script:FastWb "magazyn.xlsm"
$st.Checks = 0
$null = T "1234|SCAN|$code"
Check "szybka sciezka - kolejny SCAN = dokladnie jedno wywolanie Excela" $st.Checks 1
$st.Checks = 0
$null = T "1234|PING|"
Check "szybka sciezka - PING = dokladnie jedno wywolanie Excela"         $st.Checks 1
$st.Checks = 0
$null = T "1234|SELECT|3`tBANANY"
Check "szybka sciezka - SELECT = dokladnie jedno wywolanie Excela"       $st.Checks 1
$st.Cells["Skanowanie!B3"] = $null
$st.Row = 3; $st.Col = 2
$st.Checks = 0
$null = T "1234|MODE|REMOVE"
Check "szybka sciezka - MODE = dokladnie jedno wywolanie Excela"         $st.Checks 1
$st.Cells["Usuwanie!B3"] = $code
$st.Checks = 0
$null = T "1234|QTY|1"
Check "szybka sciezka - QTY = dokladnie jedno wywolanie Excela"          $st.Checks 1

# b) te same scenariusze: odpowiedzi szybkiej i starej sciezki maja byc identyczne
function global:Run-Scenario([string]$tryb, [string[]]$linie) {
    $global:FakeXl = New-FakeExcel
    Use-Fast $tryb
    $o = @()
    foreach ($l in $linie) { $r = T $l; $o += ([string]$r.Reply + " || " + [string]$r.Tekst + " || " + [string]$r.Log) }
    $s2 = $global:FakeXl.State
    $o += ("stan: " + $s2.Baza.GetValue(2, 4) + "," + $s2.Baza.GetValue(3, 4) + "," + $s2.Baza.GetValue(8, 4) + " | arkusz " + $s2.ActiveSheetName + " | kursor " + $s2.Row + "," + $s2.Col + " | B3=" + $s2.Cells["Skanowanie!B3"] + " | B3u=" + $s2.Cells["Usuwanie!B3"])
    return ,$o
}
$scen = @("1234|PING|", "1234|PING|FULL", "1234|SCAN|$code", "1234|SCAN|5909999999999", "1234|SCAN|123456789012", "1234|SCAN|5901234123457",
    "1234|SELECT|3`tBANANY", "1234|QTY|2", "1234|SELECT|3`tBANANY STARE", "1234|SELECT|50", "1234|SELECT|1", "1234|SELECT|3",
    "1234|MODE|REMOVE", "1234|SELECT|8", "1234|QTY|1.5", "1234|QTY|1", "1234|MODE|NEWPROD", "1234|SELECT|3", "1234|PING|", "1234|MODE|ADD", "1234|MODE|XYZ", "1234|SELECT|abc", "1234|SCAN|$code")
$oOld = Run-Scenario "old" $scen
$oFast = Run-Scenario "fast" $scen
$oMiss = Run-Scenario "missing" $scen
Check "scenariusz - tyle samo wynikow (szybka/stara)" $oFast.Count $oOld.Count
for ($i = 0; $i -lt $oOld.Count; $i++) {
    $nm = "scenariusz " + $i
    if ($i -lt $scen.Count) { $nm = $nm + ": " + $scen[$i].Replace("1234|", "").Replace("`t", " / ") } else { $nm = $nm + ": stan koncowy Excela" }
    Check ($nm + " (szybka = stara)")          $oFast[$i] $oOld[$i]
    Check ($nm + " (brak makr v20 = stara)")   $oMiss[$i] $oOld[$i]
}

# c) wpisanie ilosci zmienia dane - nigdy nie jest powtarzane po nieznanym bledzie
$global:FakeXl = New-FakeExcel
$st = $global:FakeXl.State
Use-Fast "fast"
$st.Cells["Skanowanie!B3"] = $code
$st.FastThrow = -2147417851; $st.FastThrowAfter = $true
$r = T "1234|QTY|2"
Check "szybka sciezka - QTY: blad po wpisaniu ilosci = ERR z ostrzezeniem" ($r.Reply.StartsWith("ERR" + $tab + "Nie udało się potwierdzić zapisu ilości")) $true
Check "szybka sciezka - QTY: ilosc dopisana tylko raz"       ([double]$st.Baza.GetValue(2, 4)) 27.0
Check "szybka sciezka - QTY: makro uruchomione tylko raz"    $st.RunCount 1
Check "szybka sciezka - QTY: po bledzie nie wylacza szybkiej sciezki" ($script:FastOffUntil -le [DateTime]::UtcNow) $true
$global:FakeXl = New-FakeExcel
$st = $global:FakeXl.State
Use-Fast "fast"
$st.Cells["Skanowanie!B3"] = $code
$st.FastThrow = -2147417851; $st.FastThrowAfter = $false
$r = T "1234|QTY|2"
Check "szybka sciezka - QTY: blad przed zapisem = ERR (bez ponawiania starą sciezka)" ($r.Reply.StartsWith("ERR" + $tab + "Nie udało się potwierdzić zapisu ilości")) $true
Check "szybka sciezka - QTY: nic nie dopisano"               ([double]$st.Baza.GetValue(2, 4)) 25.0
Check "szybka sciezka - QTY: makro uruchomione tylko raz"    $st.RunCount 1

# d) nieoczekiwany blad makra przy odczycie: stara sciezka daje poprawna odpowiedz, szybka sciezka robi przerwe 30 s
$global:FakeXl = New-FakeExcel
$st = $global:FakeXl.State
Use-Fast "fast"
$st.FastThrow = -2147417851
$r = T "1234|SCAN|$code"
Check "szybka sciezka - SCAN po bledzie makra: stara sciezka odpowiada" ($r.Reply.StartsWith("OK" + $tab + "FOUND" + $tab + "ADD" + $tab + "SOKOŁÓW PARÓWKI")) $true
Check "szybka sciezka - po bledzie przerwa w uzyciu makr" ($script:FastOffUntil -gt [DateTime]::UtcNow) $true
$ile = $st.RunCount
$null = T "1234|SCAN|$code"
Check "szybka sciezka - w czasie przerwy makra nie sa wolane" $st.RunCount $ile

# e) stary plik bez makr v20: dwie proby, potem przerwa; wszystko dziala jak dotad
$global:FakeXl = New-FakeExcel
$st = $global:FakeXl.State
Use-Fast "missing"
$r = T "1234|SCAN|$code"
Check "brak makr v20 - SCAN dziala starą sciezka" ($r.Reply.StartsWith("OK" + $tab + "FOUND" + $tab + "ADD" + $tab + "SOKOŁÓW PARÓWKI")) $true
Check "brak makr v20 - dwie proby makra (z odswiezeniem nazwy skoroszytu)" $st.RunCount 2
Check "brak makr v20 - potem przerwa 30 s" ($script:FastOffUntil -gt [DateTime]::UtcNow) $true
$null = T "1234|PING|"
Check "brak makr v20 - w czasie przerwy nie probuje ponownie" $st.RunCount 2
Check "brak makr v20 - nie zostaje nazwa skoroszytu w pamieci" $script:FastWb ""
$st.Cells["Skanowanie!B3"] = $code
$r = T "1234|QTY|2"
Check "brak makr v20 - QTY dziala starą sciezka" $r.Reply ("OK" + $tab + "DONE" + $tab + "Dodano 2 szt. do: SOKOŁÓW PARÓWKI (bylo 25, jest 27)")
Check "brak makr v20 - QTY: ilosc dopisana raz" ([double]$st.Baza.GetValue(2, 4)) 27.0

# f) w Excelu aktywny inny skoroszyt: makra odpowiadaja OTHERWB / aktywny=0 i odbiornik uzywa starej sciezki (nic nie zostalo zrobione przez makro)
$global:FakeXl = New-FakeExcel
$st = $global:FakeXl.State
Use-Fast "fast"
$st.FastOtherWb = $true
$r = T "1234|SCAN|$code"
Check "inny skoroszyt - SCAN: stara sciezka"                ($r.Reply.StartsWith("OK" + $tab + "FOUND" + $tab + "ADD" + $tab + "SOKOŁÓW PARÓWKI")) $true
$r = T "1234|SELECT|3`tBANANY"
Check "inny skoroszyt - SELECT: stara sciezka"              ($r.Reply.StartsWith("OK" + $tab + "FOUND" + $tab + "ADD" + $tab + "BANANY")) $true
Check "inny skoroszyt - SELECT: B3 wpisane raz"             $st.Cells["Skanowanie!B3"] "BANANY (#3)"
$r = T "1234|QTY|1"
Check "inny skoroszyt - QTY: stara sciezka, ilosc raz"      $r.Reply ("OK" + $tab + "DONE" + $tab + "Dodano 1 szt. do: BANANY (bylo 1.5, jest 2.5)")
Check "inny skoroszyt - QTY: stan w Bazie"                  ([double]$st.Baza.GetValue(3, 4)) 2.5

# g) kursor czeka w polu Ilosc, aktywny arkusz Baza, zajety Excel
$global:FakeXl = New-FakeExcel -ActiveSheet "Skanowanie" -Row 3 -Col 3
$st = $global:FakeXl.State
Use-Fast "fast"
$r = T "1234|SELECT|3"
Check "szybka sciezka - SELECT gdy kursor czeka w polu Ilosc" $r.Reply ("BUSY" + $tab + "WAITING")
Check "szybka sciezka - SELECT WAITING: jedno makro"           $st.RunCount 1
$r = T "1234|SCAN|$code"
Check "szybka sciezka - SCAN gdy kursor czeka w polu Ilosc"    $r.Reply ("BUSY" + $tab + "WAITING")
$global:FakeXl = New-FakeExcel -ActiveSheet "Baza"
Use-Fast "fast"
Check "szybka sciezka - SELECT w arkuszu Baza"  (T "1234|SELECT|3").Reply ("ERR" + $tab + "W Excelu aktywny jest arkusz 'Baza'. Wybierz tryb Dodawanie lub Usuwanie.")
$global:FakeXl = New-FakeExcel
$st = $global:FakeXl.State
Use-Fast "fast"
$null = T "1234|SCAN|$code"
$st.BusyHr = -2147418111
Check "szybka sciezka - SELECT gdy Excel zajety (po zapamietaniu skoroszytu)" (T "1234|SELECT|3`tBANANY").Reply ("BUSY" + $tab + "EXCEL")
$st.Cells["Skanowanie!B3"] = $code
Check "szybka sciezka - QTY gdy Excel zajety"    (T "1234|QTY|2").Reply ("BUSY" + $tab + "EXCEL")
Check "szybka sciezka - QTY zajety: nic nie dopisano" ([double]$st.Baza.GetValue(2, 4)) 25.0
Check "szybka sciezka - MODE gdy Excel zajety"   (T "1234|MODE|REMOVE").Reply ("BUSY" + $tab + "EXCEL")
Check "szybka sciezka - PING gdy Excel zajety"   (T "1234|PING|").Reply ("OK" + $tab + "PING" + $tab + "COM" + $tab + "NONE" + $tab + "8" + $tab + "0" + $tab + "" + $tab + "" + $tab + "0")
Check "szybka sciezka - zajety Excel nie wylacza makr" ($script:FastOffUntil -le [DateTime]::UtcNow) $true
$global:FakeXl = New-FakeExcel

# --- wykrywanie komputera ---
Check "Wykrywanie - odpowiedz na SKANER?"     (Handle-Discovery "SKANER?") ("SKANER!" + $tab + $env:COMPUTERNAME + $tab + "5599" + $tab + "7")
Check "Wykrywanie - tolerancja bialych znakow" (Handle-Discovery "SKANER?`r`n") ("SKANER!" + $tab + $env:COMPUTERNAME + $tab + "5599" + $tab + "7")
Check "Wykrywanie - ignoruje inne wiadomosci" ($null -eq (Handle-Discovery "cos innego")) $true
Check "Wykrywanie - wielkosc liter ma znaczenie" ($null -eq (Handle-Discovery "skaner?")) $true

# --- konsola: wylaczenie QuickEdit nie moze rzucac wyjatku (w CI nie ma konsoli - wynik moze byc False) ---
$qe = $null
try { $qe = [SkanerConsole]::WylaczQuickEdit(); $qeOk = $true } catch { $qeOk = $false }
Check "SkanerConsole.WylaczQuickEdit nie rzuca wyjatku" $qeOk $true

# --- autostart: skrot w folderze Autostart ---
$asScript = (Resolve-Path (Join-Path $PSScriptRoot "..\odbiornik\autostart.ps1")).Path
$asTokens = $null; $asErrs = $null
[void][System.Management.Automation.Language.Parser]::ParseFile($asScript, [ref]$asTokens, [ref]$asErrs)
Check "skladnia autostart.ps1 (bledy parsera)" $asErrs.Count 0
$asDir = Join-Path $env:TEMP ("autostart-test-" + [guid]::NewGuid().ToString("N"))
New-Item -ItemType Directory -Path $asDir | Out-Null
$null = & powershell.exe -NoProfile -ExecutionPolicy Bypass -File $asScript on -Folder $asDir
Check "autostart on - kod wyjscia" $LASTEXITCODE 0
$lnk = Join-Path $asDir "Odbiornik skanera do Excela.lnk"
Check "autostart on - powstal skrot" (Test-Path $lnk) $true
if (Test-Path $lnk) {
    $sc = (New-Object -ComObject WScript.Shell).CreateShortcut($lnk)
    Check "autostart - skrot uruchamia powershell.exe" ($sc.TargetPath -like "*powershell.exe") $true
    Check "autostart - skrot wskazuje odbiornik.ps1"  ($sc.Arguments -like "*odbiornik.ps1*") $true
    Check "autostart - okno zminimalizowane (WindowStyle 7)" ([int]$sc.WindowStyle) 7
}
$null = & powershell.exe -NoProfile -ExecutionPolicy Bypass -File $asScript off -Folder $asDir
Check "autostart off - kod wyjscia" $LASTEXITCODE 0
Check "autostart off - skrot usuniety" (Test-Path $lnk) $false
$null = & powershell.exe -NoProfile -ExecutionPolicy Bypass -File $asScript off -Folder $asDir
Check "autostart off drugi raz - bez bledu" $LASTEXITCODE 0
$null = & powershell.exe -NoProfile -ExecutionPolicy Bypass -File $asScript cos -Folder $asDir
Check "autostart - nieznana akcja konczy sie bledem" $LASTEXITCODE 1
Remove-Item $asDir -Recurse -Force -ErrorAction SilentlyContinue

# --- 7. prawdziwy proces: TCP na porcie 5599 (bez Excela na maszynie testowej) ---
Remove-Item Env:SKANER_NOLOOP -ErrorAction SilentlyContinue
$outFile = Join-Path $env:TEMP "odbiornik-out.txt"
$errFile = Join-Path $env:TEMP "odbiornik-err.txt"
$proc = Start-Process -FilePath "powershell.exe" -ArgumentList @("-NoProfile", "-ExecutionPolicy", "Bypass", "-File", (Resolve-Path $recv).Path) -PassThru -WindowStyle Hidden -RedirectStandardOutput $outFile -RedirectStandardError $errFile

function global:Send-Line([string]$line) {
    $c = New-Object System.Net.Sockets.TcpClient
    $c.Connect("127.0.0.1", 5599)
    $c.ReceiveTimeout = 8000
    $s = $c.GetStream()
    $b = (New-Object System.Text.UTF8Encoding($false)).GetBytes($line + "`n")
    $s.Write($b, 0, $b.Length)
    $s.Flush()
    $rd = New-Object System.IO.StreamReader($s, [System.Text.Encoding]::UTF8)
    $resp = $rd.ReadLine()
    $c.Close()
    return $resp
}

$ready = $false
for ($i = 0; $i -lt 40; $i++) {
    try { $x = Send-Line "1234|PING|"; $ready = $true; break } catch { Start-Sleep -Milliseconds 500 }
}
Check "proces odbiornika nasluchuje na porcie" $ready $true
if ($ready) {
    Check "TCP: PING"                     (Send-Line "1234|PING|") ("OK" + $tab + "PING" + $tab + "NOCOM" + $tab + "NONE" + $tab + "8" + $tab + "0" + $tab + "" + $tab + "" + $tab + "0")
    Check "TCP: zly PIN (polskie znaki)"  (Send-Line "0000|PING|") ("ERR" + $tab + "Zły PIN.")
    Check "TCP: niedozwolone znaki"       (Send-Line "1234|SCAN|a+b") ("ERR" + $tab + "Kod zawiera niedozwolone znaki.")
    Check "TCP: QTY bez Excela"           (Send-Line "1234|QTY|2") ("ERR" + $tab + "Odbiornik nie widzi otwartego Excela.")
    Check "TCP: SCAN bez Excela"          (Send-Line "1234|SCAN|5900000000017") ("OK" + $tab + "TYPED")
    # wykrywanie komputera przez UDP (127.0.0.1:5598)
    $uc = New-Object System.Net.Sockets.UdpClient
    $uc.Client.ReceiveTimeout = 4000
    $ub = [System.Text.Encoding]::UTF8.GetBytes("SKANER?")
    $odp = $null
    for ($i = 0; $i -lt 5 -and $null -eq $odp; $i++) {
        [void]$uc.Send($ub, $ub.Length, "127.0.0.1", 5598)
        try {
            $rep = New-Object System.Net.IPEndPoint([System.Net.IPAddress]::Any, 0)
            $odp = [System.Text.Encoding]::UTF8.GetString($uc.Receive([ref]$rep))
        } catch { $odp = $null }
    }
    $uc.Close()
    Check "UDP: odpowiedz na SKANER?" $odp ("SKANER!" + $tab + $env:COMPUTERNAME + $tab + "5599" + $tab + "7")
    Start-Sleep -Milliseconds 800
    Check "TCP: proces zyje po wpisaniu klawiszy (PING)" (Send-Line "1234|PING|") ("OK" + $tab + "PING" + $tab + "NOCOM" + $tab + "NONE" + $tab + "8" + $tab + "0" + $tab + "" + $tab + "" + $tab + "0")
    Check "TCP: MODE bez Excela"          (Send-Line "1234|MODE|REMOVE") ("ERR" + $tab + "Odbiornik nie widzi otwartego Excela.")
    Check "TCP: SEARCH bez Excela"        (Send-Line "1234|SEARCH|parowki") ("ERR" + $tab + "Odbiornik nie widzi otwartego Excela.")
    Check "TCP: nowy produkt - polskie znaki w nazwie"  (Send-Line ("1234|ADDPROD|" + $tab + "ŻÓŁTY SER" + $tab + "1" + $tab + "szt." + $tab + "23" + $tab + "5")) ("ERR" + $tab + "Odbiornik nie widzi otwartego Excela.")
}
try { Stop-Process -Id $proc.Id -Force } catch { }
Write-Output "----- wyjscie procesu odbiornika -----"
if (Test-Path $outFile) { Get-Content $outFile | ForEach-Object { Write-Output $_ } }
if (Test-Path $errFile) { Get-Content $errFile | ForEach-Object { Write-Output ("ERR: " + $_) } }

Write-Output ""
Write-Output ("WYNIK: zaliczone " + $global:Pass + ", niezaliczone " + $global:Fail)
if ($global:Fail -gt 0) { exit 1 }
exit 0
