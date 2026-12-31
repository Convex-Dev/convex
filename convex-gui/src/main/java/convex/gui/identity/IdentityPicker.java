package convex.gui.identity;

import java.awt.BorderLayout;
import java.awt.Component;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

import javax.swing.AbstractListModel;
import javax.swing.ComboBoxModel;
import javax.swing.JComboBox;
import javax.swing.JList;
import javax.swing.ListCellRenderer;

import convex.auth.did.DID;
import convex.auth.did.DIDKeyAuthorizer;
import convex.core.crypto.wallet.AWalletEntry;
import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.gui.components.LatticePanel;
import convex.gui.identity.IdentityChip.Form;
import convex.gui.keys.KeyRing;
import convex.gui.node.UserAddressBook;
import convex.gui.utils.UpdateTrigger;

/**
 * Chooses whom to act as in a context, such as a node, from the user's identities
 * there: each key in the key ring, then each identity in the address book that the
 * context accepts one of those keys for. The list is worked out from both as they
 * change and kept nowhere. Each is shown with the names the address book and the
 * context know for it, so a view needs no other display of who is acting.
 * Construct on the EDT.
 *
 * <p>Choosing unlocks nothing. The view that acts asks
 * {@link convex.gui.keys.KeyAccess#signerFor(Component, Identity, DIDKeyAuthorizer)}
 * for the key.
 */
@SuppressWarnings("serial")
public class IdentityPicker extends LatticePanel<AVector<AVector<ACell>>> {

	private final Choices choices=new Choices();
	private final JComboBox<AVector<ACell>> combo=new JComboBox<>(choices);
	private AString selected;

	/**
	 * Creates a picker with no one selected
	 * @param keyRing Key ring holding the user's keys
	 * @param addressBook The user's address book
	 * @param binding Binding of the context
	 * @param claimed Names claimed in the context
	 * @param chosen Told on the EDT of each identity the user chooses, or null for no one
	 */
	public IdentityPicker(KeyRing keyRing, UserAddressBook addressBook, DIDKeyAuthorizer binding,
			ClaimedNames claimed, Consumer<Identity> chosen) {
		super(()->identities(keyRing, addressBook, binding, claimed),
			UpdateTrigger.any(UpdateTrigger.changes(keyRing.listModel()), addressBook.changes(), claimed.changes()));
		setLayout(new BorderLayout());
		combo.setRenderer(new Renderer(keyRing, binding));
		combo.setFocusable(false);
		combo.addActionListener(e->{
			AString did=did(choices.selected);
			// A change to the list signals as a choice does
			if (Objects.equals(did, selected)) return;
			selected=did;
			chosen.accept((did==null)?null:Identity.of(did));
		});
		add(combo);
	}

	/**
	 * Works out the user's identities in a context, as rows of a DID, the user's own
	 * name for it and the name it claims, either nil if there is none, and whether its
	 * key is locked. Those of the keys come first, in key ring order.
	 */
	static AVector<AVector<ACell>> identities(KeyRing keyRing, UserAddressBook addressBook, DIDKeyAuthorizer binding,
			ClaimedNames claimed) {
		Set<AString> dids=new LinkedHashSet<>();
		for (AWalletEntry entry: keyRing.getEntries()) dids.add(DID.forKey(entry.getPublicKey()));
		addressBook.identities().stream().sorted().forEach(dids::add);
		AVector<AVector<ACell>> rows=Vectors.empty();
		for (AString did: dids) {
			AWalletEntry signer=Identity.of(did).signer(keyRing, binding);
			if (signer==null) continue;
			rows=rows.conj(Vectors.of(did, addressBook.name(did), claimed.name(did), CVMBool.create(signer.isLocked())));
		}
		return rows;
	}

	private static AString did(AVector<ACell> row) {
		return (row==null)?null:(AString)row.get(0);
	}

	/**
	 * Shows an identity as selected, whether or not it is listed, without reporting
	 * it as chosen
	 * @param did DID to select, or null for no one
	 */
	public void select(AString did) {
		selected=did;
		choices.select(did);
	}

	/**
	 * @return The DID selected, or null for no one
	 */
	public AString getSelected() {
		return selected;
	}

	@Override
	public void setEnabled(boolean enabled) {
		super.setEnabled(enabled);
		combo.setEnabled(enabled);
	}

	@Override
	protected void render(AVector<AVector<ACell>> rows) {
		choices.setRows(rows);
	}

	/** The rows to choose from, then null for no one */
	private static class Choices extends AbstractListModel<AVector<ACell>> implements ComboBoxModel<AVector<ACell>> {
		private AVector<AVector<ACell>> rows=Vectors.empty();
		private AVector<ACell> selected;

		void setRows(AVector<AVector<ACell>> rows) {
			this.rows=rows;
			selected=find(did(selected));
			fireContentsChanged(this, 0, getSize()-1);
		}

		void select(AString did) {
			setSelectedItem(find(did));
		}

		/** The row for a DID, which need not be listed, as when its key has left the key ring */
		private AVector<ACell> find(AString did) {
			if (did==null) return null;
			for (AVector<ACell> row: rows) if (did.equals(did(row))) return row;
			return did.equals(did(selected))?selected:Vectors.of(did, null, null, null);
		}

		@SuppressWarnings("unchecked")
		@Override
		public void setSelectedItem(Object row) {
			selected=(AVector<ACell>)row;
			fireContentsChanged(this, -1, -1);
		}

		@Override
		public Object getSelectedItem() {
			return selected;
		}

		@Override
		public int getSize() {
			return (int)rows.count()+1;
		}

		@Override
		public AVector<ACell> getElementAt(int index) {
			return (index<rows.count())?rows.get(index):null;
		}
	}

	/** Shows a row as a full chip, with its status as it is when painted */
	private static class Renderer implements ListCellRenderer<AVector<ACell>> {
		private final IdentityChip chip;
		private final DIDKeyAuthorizer binding;

		Renderer(KeyRing keyRing, DIDKeyAuthorizer binding) {
			this.chip=new IdentityChip(keyRing, Form.FULL);
			this.binding=binding;
		}

		@Override
		public Component getListCellRendererComponent(JList<? extends AVector<ACell>> list, AVector<ACell> row, int index,
				boolean isSelected, boolean cellHasFocus) {
			if (row==null) chip.showNone("<no one>");
			else chip.setIdentity(Identity.of(did(row)), Names.of(row.get(1), row.get(2)), binding);
			chip.setOpaque(isSelected);
			if (isSelected) chip.setBackground(list.getSelectionBackground());
			return chip;
		}
	}
}
