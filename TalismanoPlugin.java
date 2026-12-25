package it.talismano;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.block.*;
import org.bukkit.event.player.*;
import org.bukkit.inventory.*;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.util.EulerAngle;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.*;

public final class TalismanoPlugin extends JavaPlugin implements Listener {
    // Impostazioni
    private static final int INTERVALLO = 2;                    // tick tra due fotogrammi
    private static final int FOTOGRAMMI_PER_FILE = 600;         // circa 1 minuto
    private static final double RAGGIO = 32;
    private static final double PROBABILITA_CRISTALLO = 0.05;

    // Solo dati semplici: così si possono leggere e scrivere fuori dal thread principale
    record Posa(UUID id, String nome, String mondo, double x, double y, double z, float yaw, float pitch,
                byte[][] oggetti, boolean colpo) {}   // oggetti: 4 pezzi di armatura + mano
    record Punto(String mondo, int x, int y, int z) {}
    record Modifica(Punto pos, String prima, String dopo) {}
    record Fotogramma(long tempo, List<Posa> pose, List<Modifica> modifiche) {}

    private List<Fotogramma> corrente = new ArrayList<>();
    private List<Modifica> modifiche = new ArrayList<>();
    private final Set<UUID> colpi = new HashSet<>();
    private final Map<UUID, Replay> replay = new HashMap<>();
    private final ExecutorService disco = Executors.newSingleThreadExecutor();
    private Path cartella;
    private NamespacedKey chiaveCristallo, chiaveTalismano;

    @Override
    public void onEnable() {
        cartella = getDataFolder().toPath().resolve("storia");
        try {
            Files.createDirectories(cartella);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
        chiaveCristallo = new NamespacedKey(this, "cristallo");
        chiaveTalismano = new NamespacedKey(this, "talismano");

        ShapedRecipe ricetta = new ShapedRecipe(new NamespacedKey(this, "ricetta_talismano"),
                oggetto(Material.CLOCK, "Talismano del Tempo", chiaveTalismano));
        ricetta.shape(" C ", "COC", " C ");
        ricetta.setIngredient('C', new RecipeChoice.ExactChoice(cristallo()));
        ricetta.setIngredient('O', Material.CLOCK);
        getServer().addRecipe(ricetta);

        getServer().getPluginManager().registerEvents(this, this);
        getServer().getScheduler().runTaskTimer(this, this::registra, INTERVALLO, INTERVALLO);
    }

    @Override
    public void onDisable() {
        new ArrayList<>(replay.values()).forEach(Replay::ferma);
        salva();
        disco.close(); // aspetta la fine delle scritture
    }

    private ItemStack cristallo() {
        return oggetto(Material.ECHO_SHARD, "Cristallo del Tempo", chiaveCristallo);
    }

    private ItemStack oggetto(Material tipo, String nome, NamespacedKey chiave) {
        ItemStack item = new ItemStack(tipo);
        item.editMeta(m -> {
            m.displayName(Component.text(nome, NamedTextColor.AQUA));
            m.addEnchant(Enchantment.UNBREAKING, 1, true);
            m.addItemFlags(ItemFlag.HIDE_ENCHANTS);
            m.getPersistentDataContainer().set(chiave, PersistentDataType.BOOLEAN, true);
        });
        return item;
    }

    private static byte[] bytes(ItemStack i) {
        return i == null || i.isEmpty() ? new byte[0] : i.serializeAsBytes();
    }

    private static ItemStack item(byte[] b) {
        return b.length == 0 ? ItemStack.empty() : ItemStack.deserializeBytes(b);
    }

    private void registra() {
        List<Posa> pose = new ArrayList<>();
        for (Player p : getServer().getOnlinePlayers()) {
            if (p.getGameMode() == GameMode.SPECTATOR || p.isInvisible()) continue;
            ItemStack[] a = p.getInventory().getArmorContents();
            Location l = p.getLocation();
            byte[][] oggetti = { bytes(a[0]), bytes(a[1]), bytes(a[2]), bytes(a[3]),
                    bytes(p.getInventory().getItemInMainHand()) };
            pose.add(new Posa(p.getUniqueId(), p.getName(), l.getWorld().getName(), l.getX(), l.getY(), l.getZ(),
                    l.getYaw(), l.getPitch(), oggetti, colpi.contains(p.getUniqueId())));
        }
        colpi.clear();
        if (pose.isEmpty() && modifiche.isEmpty()) return; // server vuoto: non si salva nulla
        corrente.add(new Fotogramma(System.currentTimeMillis(), pose, modifiche));
        modifiche = new ArrayList<>();
        if (corrente.size() >= FOTOGRAMMI_PER_FILE) salva();
    }

    private void salva() {
        if (corrente.isEmpty()) return;
        List<Fotogramma> dati = corrente;
        corrente = new ArrayList<>();
        disco.execute(() -> scrivi(dati));
    }

    private void scrivi(List<Fotogramma> dati) {
        Path file = cartella.resolve(dati.getFirst().tempo() + ".dat");
        Path tmp = cartella.resolve("tmp");
        try {
            try (DataOutputStream o = new DataOutputStream(new BufferedOutputStream(
                    new GZIPOutputStream(Files.newOutputStream(tmp))))) {
                o.writeInt(dati.size());
                for (Fotogramma f : dati) {
                    o.writeLong(f.tempo());
                    o.writeInt(f.pose().size());
                    for (Posa p : f.pose()) {
                        o.writeUTF(p.id().toString());
                        o.writeUTF(p.nome());
                        o.writeUTF(p.mondo());
                        o.writeDouble(p.x()); o.writeDouble(p.y()); o.writeDouble(p.z());
                        o.writeFloat(p.yaw()); o.writeFloat(p.pitch());
                        for (byte[] b : p.oggetti()) { o.writeInt(b.length); o.write(b); }
                        o.writeBoolean(p.colpo());
                    }
                    o.writeInt(f.modifiche().size());
                    for (Modifica m : f.modifiche()) {
                        o.writeUTF(m.pos().mondo());
                        o.writeInt(m.pos().x()); o.writeInt(m.pos().y()); o.writeInt(m.pos().z());
                        o.writeUTF(m.prima()); o.writeUTF(m.dopo());
                    }
                }
            }
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException ex) {
            getLogger().warning("Impossibile salvare la storia: " + ex.getMessage());
        }
    }

    private List<Fotogramma> leggi(Path file) {
        List<Fotogramma> dati = new ArrayList<>();
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(
                new GZIPInputStream(Files.newInputStream(file))))) {
            for (int n = in.readInt(); n > 0; n--) {
                long tempo = in.readLong();
                List<Posa> pose = new ArrayList<>();
                for (int k = in.readInt(); k > 0; k--) {
                    UUID id = UUID.fromString(in.readUTF());
                    String nome = in.readUTF(), mondo = in.readUTF();
                    double x = in.readDouble(), y = in.readDouble(), z = in.readDouble();
                    float yaw = in.readFloat(), pitch = in.readFloat();
                    byte[][] oggetti = new byte[5][];
                    for (int i = 0; i < 5; i++) oggetti[i] = in.readNBytes(in.readInt());
                    pose.add(new Posa(id, nome, mondo, x, y, z, yaw, pitch, oggetti, in.readBoolean()));
                }
                List<Modifica> mod = new ArrayList<>();
                for (int k = in.readInt(); k > 0; k--) {
                    Punto punto = new Punto(in.readUTF(), in.readInt(), in.readInt(), in.readInt());
                    mod.add(new Modifica(punto, in.readUTF(), in.readUTF()));
                }
                dati.add(new Fotogramma(tempo, pose, mod));
            }
        } catch (IOException ex) {
            getLogger().warning("File di storia illeggibile: " + file.getFileName());
        }
        return dati;
    }

    private static long inizio(Path file) {
        return Long.parseLong(file.getFileName().toString().replace(".dat", ""));
    }

    @EventHandler
    public void onColpo(PlayerAnimationEvent e) {
        if (e.getAnimationType() == PlayerAnimationType.ARM_SWING) colpi.add(e.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onRottura(BlockBreakEvent e) {
        Block b = e.getBlock();
        modifiche.add(new Modifica(punto(b), b.getBlockData().getAsString(), "minecraft:air"));

        String tipo = b.getType().name();
        Player p = e.getPlayer();
        if (tipo.startsWith("DEEPSLATE_") && tipo.endsWith("_ORE")
                && p.getGameMode() == GameMode.SURVIVAL
                && !p.getInventory().getItemInMainHand().containsEnchantment(Enchantment.SILK_TOUCH)
                && ThreadLocalRandom.current().nextDouble() < PROBABILITA_CRISTALLO) {
            b.getWorld().dropItemNaturally(b.getLocation(), cristallo());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPiazzamento(BlockPlaceEvent e) {
        modifiche.add(new Modifica(punto(e.getBlock()),
                e.getBlockReplacedState().getBlockData().getAsString(), e.getBlock().getBlockData().getAsString()));
    }

    private static Punto punto(Block b) {
        return new Punto(b.getWorld().getName(), b.getX(), b.getY(), b.getZ());
    }

    private boolean talismano(ItemStack item) {
        return item != null && item.hasItemMeta()
                && item.getItemMeta().getPersistentDataContainer().has(chiaveTalismano);
    }

    // Destro: tutto il passato. Sinistro: velocità. Shift + destro: ferma.
    @EventHandler
    public void onUso(PlayerInteractEvent e) {
        if (e.getHand() != EquipmentSlot.HAND || !talismano(e.getItem())) return;
        Player p = e.getPlayer();
        Replay r = replay.get(p.getUniqueId());
        if (e.getAction().isRightClick()) {
            e.setCancelled(true);
            if (r == null) avvia(p, 0);
            else if (p.isSneaking()) r.ferma();
        } else if (e.getAction().isLeftClick() && r != null) {
            e.setCancelled(true);
            r.velocita = r.velocita >= 64 ? 1 : r.velocita * 4;
        }
    }

    @Override
    public boolean onCommand(CommandSender chi, Command comando, String etichetta, String[] args) {
        if (!(chi instanceof Player p) || !talismano(p.getInventory().getItemInMainHand())) {
            chi.sendMessage("Devi tenere in mano il Talismano del Tempo.");
            return true;
        }
        long da = 0;
        if (args.length > 0) {
            try {
                da = System.currentTimeMillis() - Math.multiplyExact(Long.parseLong(args[0]), 60_000L);
            } catch (NumberFormatException | ArithmeticException ex) {
                return false;
            }
        }
        Replay vecchio = replay.get(p.getUniqueId());
        if (vecchio != null) vecchio.ferma();
        avvia(p, da);
        return true;
    }

    private void avvia(Player p, long da) {
        salva(); // include anche gli ultimi secondi
        Replay r = new Replay(p, da);
        replay.put(p.getUniqueId(), r);
        p.playSound(p.getLocation(), Sound.BLOCK_PORTAL_TRIGGER, 0.5f, 1.5f);
        p.sendActionBar(Component.text("Il passato riaffiora...", NamedTextColor.AQUA));
        r.runTaskTimer(this, 20, INTERVALLO);
    }

    @EventHandler
    public void onUscita(PlayerQuitEvent e) {
        Replay r = replay.get(e.getPlayer().getUniqueId());
        if (r != null) r.ferma();
    }

    /** Il flashback è visibile solo a chi usa il talismano: il mondo vero non cambia. */
    private final class Replay extends BukkitRunnable {
        private final Player spettatore;
        private final Location centro;
        private final Map<UUID, ArmorStand> fantasmi = new HashMap<>();
        private final Set<Location> toccati = new HashSet<>();
        private final Deque<Path> file = new ConcurrentLinkedDeque<>();
        private final long da, fino = System.currentTimeMillis();
        private Future<Map<Punto, String>> riavvolgi;
        private Future<List<Fotogramma>> prossimo;
        private List<Fotogramma> blocco = List.of();
        private int indice = 0;
        int velocita = 1;

        Replay(Player p, long da) {
            spettatore = p;
            centro = p.getLocation();
            this.da = da;
            String mondo = centro.getWorld().getName();
            double cx = centro.getX(), cy = centro.getY(), cz = centro.getZ();
            // In sottofondo: elenca i file e calcola com'erano i blocchi all'inizio
            riavvolgi = disco.submit(() -> {
                List<Path> tutti = new ArrayList<>();
                try (DirectoryStream<Path> d = Files.newDirectoryStream(cartella, "*.dat")) {
                    d.forEach(tutti::add);
                }
                tutti.sort(Comparator.comparingLong(TalismanoPlugin::inizio));
                int primo = 0;
                while (primo + 1 < tutti.size() && inizio(tutti.get(primo + 1)) <= da) primo++;
                file.addAll(tutti.subList(primo, tutti.size()));

                Map<Punto, String> prima = new HashMap<>();
                for (int i = tutti.size() - 1; i >= primo; i--) {
                    for (Fotogramma f : leggi(tutti.get(i)).reversed()) {
                        if (f.tempo() < da) continue;
                        for (Modifica m : f.modifiche().reversed()) {
                            Punto q = m.pos();
                            double dx = q.x() - cx, dy = q.y() - cy, dz = q.z() - cz;
                            if (q.mondo().equals(mondo) && dx * dx + dy * dy + dz * dz <= RAGGIO * RAGGIO) {
                                prima.put(q, m.prima()); // vince la modifica più vecchia
                            }
                        }
                    }
                }
                return prima;
            });
        }

        private boolean vicino(Location l) {
            return l.getWorld().equals(centro.getWorld()) && l.distanceSquared(centro) <= RAGGIO * RAGGIO;
        }

        private void mostra(Punto q, String dati) {
            if (!q.mondo().equals(centro.getWorld().getName())) return;
            Location l = new Location(centro.getWorld(), q.x(), q.y(), q.z());
            if (!vicino(l)) return;
            toccati.add(l);
            spettatore.sendBlockChange(l, Bukkit.createBlockData(dati));
        }

        @Override
        public void run() {
            if (!spettatore.getWorld().equals(centro.getWorld())) {
                ferma();
                return;
            }
            if (riavvolgi != null) {
                if (!riavvolgi.isDone()) return;
                if (riavvolgi.state() != Future.State.SUCCESS) {
                    ferma();
                    return;
                }
                riavvolgi.resultNow().forEach(this::mostra);
                riavvolgi = null;
            }
            Fotogramma ultimo = null;
            for (int passi = 0; passi < velocita; ) {
                if (indice < blocco.size()) {
                    Fotogramma f = blocco.get(indice++);
                    if (f.tempo() < da) continue;
                    if (f.tempo() > fino) { ferma(); return; }
                    f.modifiche().forEach(m -> mostra(m.pos(), m.dopo()));
                    ultimo = f;
                    passi++;
                } else if (prossimo != null) {
                    if (!prossimo.isDone()) break; // sta ancora leggendo dal disco
                    blocco = prossimo.resultNow();
                    prossimo = null;
                    indice = 0;
                } else if (!file.isEmpty()) {
                    Path f = file.removeFirst();
                    prossimo = disco.submit(() -> leggi(f));
                } else {
                    ferma();
                    return;
                }
            }
            if (ultimo != null) disegna(ultimo);
        }

        private void disegna(Fotogramma f) {
            long minuti = (fino - f.tempo()) / 60_000;
            spettatore.sendActionBar(Component.text(
                    "%d g %d h %d min fa  |  x%d".formatted(minuti / 1440, minuti / 60 % 24, minuti % 60, velocita),
                    NamedTextColor.AQUA));
            Set<UUID> presenti = new HashSet<>();
            for (Posa posa : f.pose()) {
                if (!posa.mondo().equals(centro.getWorld().getName())) continue;
                Location l = new Location(centro.getWorld(), posa.x(), posa.y(), posa.z(), posa.yaw(), posa.pitch());
                if (!vicino(l)) continue;
                presenti.add(posa.id());
                ArmorStand a = fantasmi.computeIfAbsent(posa.id(), id -> crea(posa, l));
                a.teleport(l);
                a.setHeadPose(new EulerAngle(Math.toRadians(posa.pitch()), 0, 0));
                a.setRightArmPose(new EulerAngle(Math.toRadians(posa.colpo() ? -100 : -15), 0, 0));
                ItemStack[] arm = new ItemStack[4];
                for (int i = 0; i < 3; i++) arm[i] = item(posa.oggetti()[i]);
                ItemStack testa = new ItemStack(Material.PLAYER_HEAD);
                testa.editMeta(org.bukkit.inventory.meta.SkullMeta.class,
                        m -> m.setOwningPlayer(Bukkit.getOfflinePlayer(posa.id())));
                arm[3] = testa; // la testa serve a riconoscere il giocatore
                a.getEquipment().setArmorContents(arm);
                a.getEquipment().setItemInMainHand(item(posa.oggetti()[4]));
            }
            fantasmi.entrySet().removeIf(en -> {
                if (presenti.contains(en.getKey())) return false;
                en.getValue().remove();
                return true;
            });
        }

        private ArmorStand crea(Posa posa, Location dove) {
            ArmorStand a = dove.getWorld().spawn(dove, ArmorStand.class, s -> {
                s.setVisibleByDefault(false);
                s.setPersistent(false);
                s.setMarker(true);
                s.setGravity(false);
                s.setArms(true);
                s.setBasePlate(false);
                s.setGlowing(true);
                s.customName(Component.text(posa.nome(), NamedTextColor.GRAY));
                s.setCustomNameVisible(true);
            });
            spettatore.showEntity(TalismanoPlugin.this, a);
            return a;
        }

        void ferma() {
            if (getServer().getScheduler().isQueued(getTaskId())) cancel();
            fantasmi.values().forEach(ArmorStand::remove);
            if (spettatore.getWorld().equals(centro.getWorld())) {
                toccati.forEach(l -> spettatore.sendBlockChange(l, l.getBlock().getBlockData()));
            }
            replay.remove(spettatore.getUniqueId());
        }
    }
}
