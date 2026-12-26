package org.telegram.ui;

import static org.telegram.messenger.AndroidUtilities.dp;
import static org.telegram.messenger.LocaleController.getString;

import android.content.Context;
import android.os.Bundle;
import android.graphics.Color;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.text.InputType;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.telegram.PhoneFormat.PhoneFormat;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.BillingController;
import org.telegram.messenger.Emoji;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.json.JSONObject;
import org.telegram.messenger.browser.Browser;
import org.telegram.messenger.flash.FlashBridge;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_fragment;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionBar.ThemeBind;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.ColoredImageSpan;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.LinkSpanDrawable;
import org.telegram.ui.Components.RLottieImageView;
import org.telegram.ui.Stories.recorder.ButtonWithCounterView;

public class FragmentUsernameBottomSheet {

    public static final int TYPE_USERNAME = 0;
    public static final int TYPE_PHONE = 1;

    public static void open(
        Context context,
        int type,
        String name,
        TLObject owner,
        TL_fragment.TL_collectibleInfo info,
        Theme.ResourcesProvider resourcesProvider
    ) {
        // Naruto's rule: a collectible username WITH an owner opens
        // the owner's chat; only an unowned one shows its price /
        // purchase sheet. Own usernames keep the sheet (price/info),
        // there is no owner chat to open for yourself.
        if (type == TYPE_USERNAME && owner != null) {
            JSONObject ownedInfo = FlashBridge.collectibleUsernameInfo(name);
            boolean mine = ownedInfo != null
                    && ownedInfo.optBoolean("is_mine", false)
                    || owner instanceof TLRPC.User
                            && ((TLRPC.User) owner).self;
            boolean listedForSale = ownedInfo != null
                    && !ownedInfo.isNull("listing");
            if (ownedInfo != null
                    && "owned".equals(ownedInfo.optString("status", ""))
                    && !mine && !listedForSale) {
                BaseFragment fragment = LaunchActivity.getLastFragment();
                if (fragment != null) {
                    Bundle args = new Bundle();
                    long dialogId;
                    if (owner instanceof TLRPC.User) {
                        dialogId = ((TLRPC.User) owner).id;
                        args.putLong("user_id", dialogId);
                    } else if (owner instanceof TLRPC.Chat) {
                        dialogId = -((TLRPC.Chat) owner).id;
                        args.putLong("chat_id", ((TLRPC.Chat) owner).id);
                    } else {
                        dialogId = 0;
                    }
                    if (dialogId != 0) {
                        if (!(fragment instanceof ChatActivity
                                && ((ChatActivity) fragment).getDialogId()
                                        == dialogId)) {
                            fragment.presentFragment(new ChatActivity(args));
                        }
                        return;
                    }
                }
            }
        }
        BottomSheet sheet = new BottomSheet(context, false, resourcesProvider);
        sheet.fixNavigationBarKey(Theme.key_dialogBackground);

        LinearLayout layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(16), 0, dp(16), 0);

        FrameLayout imageContainerView = new FrameLayout(context);
        ThemeBind.fillBackground(imageContainerView, Theme.createCircleDrawable(dp(80), Theme.getColor(Theme.key_featuredStickers_addButton, resourcesProvider)), ThemeBind.of(Theme.key_featuredStickers_addButton), resourcesProvider);
        layout.addView(imageContainerView, LayoutHelper.createLinear(80, 80, Gravity.CENTER_HORIZONTAL, 0, 16, 0, 16));

        RLottieImageView imageView = new RLottieImageView(context);
        imageView.setScaleType(ImageView.ScaleType.CENTER);
        int sz = type == TYPE_USERNAME ? 70 : 78;
        imageView.setAnimation(type == TYPE_USERNAME ? R.raw.fragment_username : R.raw.fragment, sz, sz);
        imageView.playAnimation();
        imageView.setColorFilter(new PorterDuffColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN));
        if (type == TYPE_USERNAME) {
            imageView.setScaleX(0.86f);
            imageView.setScaleY(0.86f);
        } else {
            imageView.setTranslationY(dp(2));
        }
        imageContainerView.addView(imageView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.CENTER));

        final String ownerName;
        if (owner instanceof TLRPC.User) {
            ownerName = UserObject.getUserName((TLRPC.User) owner);
        } else if (owner instanceof TLRPC.Chat) {
            ownerName = ((TLRPC.Chat) owner).title;
        } else {
            ownerName = "";
        }

        final String money = BillingController.getInstance().formatCurrency(info.amount, info.currency);
        final String crypto_money = BillingController.getInstance().formatCurrency(info.crypto_amount, info.crypto_currency);

        // Our server state behind this original sheet: real Stars
        // price, owner and purchase/reserve/auction state. Without it
        // (collectible phone) the original rendering is unchanged.
        final JSONObject serverInfo = type == TYPE_USERNAME
                ? FlashBridge.collectibleUsernameInfo(name) : null;
        final String serverStatus = serverInfo == null ? ""
                : serverInfo.optString("status", "");
        final String serverKind = serverInfo == null ? ""
                : serverInfo.optString("kind", "");
        final long serverPrice = serverInfo == null
                || serverInfo.isNull("price_stars") ? 0
                : serverInfo.optLong("price_stars", 0);
        final JSONObject auction = serverInfo == null ? null
                : serverInfo.optJSONObject("auction");
        final JSONObject listing = serverInfo == null
                || serverInfo.isNull("listing") ? null
                : serverInfo.optJSONObject("listing");
        final boolean mine = serverInfo != null
                && serverInfo.optBoolean("is_mine", false);
        final boolean marketplaceEnabled = serverInfo != null
                && serverInfo.optBoolean("marketplace_enabled", false);
        final long listingPrice = listing == null ? 0
                : listing.optLong("price_stars", 0);
        final boolean purchasable = serverInfo != null
                && (serverInfo.optBoolean("purchasable", false)
                        || listing != null)
                && !mine;
        final String priceText = "XTR "
                + LocaleController.formatNumber(
                        listing != null ? listingPrice : serverPrice, ',');

        String title;
        String message;
        String link;
        if (type == TYPE_USERNAME && serverInfo != null) {
            link = MessagesController.getInstance(UserConfig.selectedAccount).linkPrefix + "/" + name;
            if ("owned".equals(serverStatus)) {
                title = LocaleController.formatString(R.string.FragmentUsernameTitle, "@" + name);
                if (listing != null && !mine) {
                    message = LocaleController.formatString(R.string.CollectibleUsernameForSale, priceText);
                } else if (listing != null) {
                    message = LocaleController.formatString(R.string.CollectibleUsernameListedByYou, priceText);
                } else if (serverPrice > 0) {
                    message = LocaleController.formatString(R.string.CollectibleUsernameBought, LocaleController.formatShortDateTime(info.purchase_date), priceText);
                } else if ("reserved".equals(serverKind)) {
                    message = getString(R.string.CollectibleUsernameReserved);
                } else {
                    message = getString(R.string.CollectibleUsernameOwned);
                }
            } else if (auction != null) {
                title = LocaleController.formatString(R.string.CollectibleUsernameAvailableTitle, "@" + name);
                long bid = Math.max(serverPrice, Math.max(
                        auction.optLong("current_bid_stars", 0),
                        auction.optLong("min_bid_stars", 0)));
                message = LocaleController.formatString(R.string.CollectibleUsernameAuction,
                        "XTR " + LocaleController.formatNumber(bid, ','));
            } else if (purchasable) {
                title = LocaleController.formatString(R.string.CollectibleUsernameAvailableTitle, "@" + name);
                message = LocaleController.formatString(R.string.CollectibleUsernameAvailable, priceText);
            } else {
                title = LocaleController.formatString(R.string.CollectibleUsernameAvailableTitle, "@" + name);
                message = getString(R.string.CollectibleUsernameReserved);
            }
        } else if (type == TYPE_USERNAME) {
            title = LocaleController.formatString(R.string.FragmentUsernameTitle, "@" + name);
            message = LocaleController.formatString(R.string.FragmentUsernameMessage, LocaleController.formatShortDateTime(info.purchase_date), crypto_money, TextUtils.isEmpty(money) ? "" : "(" + money + ")");
            link = MessagesController.getInstance(UserConfig.selectedAccount).linkPrefix + "/" + name;
        } else if (type == TYPE_PHONE) {
            title = LocaleController.formatString(R.string.FragmentPhoneTitle, PhoneFormat.getInstance().format("+" + name));
            message = LocaleController.formatString(R.string.FragmentPhoneMessage, LocaleController.formatShortDateTime(info.purchase_date), crypto_money, TextUtils.isEmpty(money) ? "" : "(" + money + ")");
            link = PhoneFormat.getInstance().format("+" + name);
        } else {
            return;
        }

        Runnable copy = link != null ? () -> {
            AndroidUtilities.addToClipboard(link);
            if (type == TYPE_PHONE) {
                BulletinFactory.of(sheet.getContainer(), resourcesProvider).createCopyBulletin(getString(R.string.PhoneCopied)).show();
            } else {
                BulletinFactory.of(sheet.getContainer(), resourcesProvider).createCopyLinkBulletin().show();
            }
        } : null;

        CharSequence titleSpanned = AndroidUtilities.replaceSingleTag(title, copy);

        final SpannableString tonIcon = new SpannableString("TON");
        ColoredImageSpan span = new ColoredImageSpan(R.drawable.mini_gram_16);
        span.recolorDrawable = false;
        span.setWidth(dp(13));
        tonIcon.setSpan(span, 0, tonIcon.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        CharSequence messageSpanned = AndroidUtilities.replaceCharSequence("TON", AndroidUtilities.replaceTags(message), tonIcon);
        if (serverInfo != null) {
            // Stars price: XTR marker becomes the original star glyph.
            final SpannableString starIcon = new SpannableString("XTR");
            ColoredImageSpan starSpan = new ColoredImageSpan(R.drawable.star_small_inner);
            starSpan.setWidth(dp(13));
            starIcon.setSpan(starSpan, 0, starIcon.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            messageSpanned = AndroidUtilities.replaceCharSequence("XTR", messageSpanned, starIcon);
        }

        TextView headerView = new LinkSpanDrawable.LinksTextView(context);
        headerView.setTypeface(AndroidUtilities.bold());
        headerView.setGravity(Gravity.CENTER);
        ThemeBind.textColor(headerView, Theme.key_dialogTextBlack, resourcesProvider);
        ThemeBind.linkTextColor(headerView, Theme.key_windowBackgroundWhiteBlueText2, resourcesProvider);
        headerView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        headerView.setText(titleSpanned);
        layout.addView(headerView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 42, 0, 42, 0));

        FrameLayout chipLayout = new FrameLayout(context);
        ThemeBind.fillBackground(chipLayout, Theme.createRoundRectDrawable(dp(28), dp(28), Theme.getColor(Theme.key_groupcreate_spanBackground, resourcesProvider)), ThemeBind.of(Theme.key_groupcreate_spanBackground), resourcesProvider);

        BackupImageView chipAvatar = new BackupImageView(context);
        chipAvatar.setRoundRadius(dp(28));
        AvatarDrawable avatarDrawable = new AvatarDrawable();
        if (owner != null) {
            avatarDrawable.setInfo(owner);
            chipAvatar.setForUserOrChat(owner, avatarDrawable);
        }
        chipLayout.addView(chipAvatar, LayoutHelper.createFrame(28, 28, Gravity.LEFT | Gravity.TOP));

        TextView chipText = new TextView(context);
        ThemeBind.textColor(chipText, Theme.key_dialogTextBlack, resourcesProvider);
        chipText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        chipText.setSingleLine();
        chipText.setText(Emoji.replaceEmoji(ownerName, chipText.getPaint().getFontMetricsInt(), false));
        chipLayout.addView(chipText, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL | Gravity.LEFT, 37, 0, 10, 0));

        if (owner != null && (serverInfo == null
                || "owned".equals(serverStatus))) {
            layout.addView(chipLayout, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, 28, Gravity.CENTER_HORIZONTAL, 42, 10, 42, 18));
        }

        TextView descriptionView = new TextView(context);
        descriptionView.setGravity(Gravity.CENTER);
        ThemeBind.textColor(descriptionView, Theme.key_dialogTextBlack, resourcesProvider);
        descriptionView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        descriptionView.setText(messageSpanned);
        layout.addView(descriptionView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 32, 0, 32, 19));

        ButtonWithCounterView button = new ButtonWithCounterView(context, resourcesProvider).setRound();
        if (purchasable) {
            // Available on our server: buy with Stars in this same
            // original sheet (server deducts atomically; confirmation
            // shows the real price first).
            button.setText(getString(R.string.CollectibleUsernameBuy), false);
            button.setOnClickListener(v -> {
                AlertDialog.Builder builder = new AlertDialog.Builder(context, resourcesProvider);
                builder.setTitle("@" + name);
                builder.setMessage(LocaleController.formatString(R.string.CollectibleUsernameBuyConfirm, name, priceText));
                builder.setPositiveButton(getString(R.string.CollectibleUsernameBuy), (dialog, which) -> {
                    java.util.function.Consumer<String> afterBuy = error -> AndroidUtilities.runOnUIThread(() -> {
                        if (error == null) {
                            BulletinFactory.of(sheet.getContainer(), resourcesProvider)
                                    .createSimpleBulletin(R.drawable.msg_premium_badge,
                                            LocaleController.formatString(R.string.CollectibleUsernameBoughtSuccess, name))
                                    .show();
                            sheet.dismiss();
                        } else {
                            BulletinFactory.of(sheet.getContainer(), resourcesProvider)
                                    .createErrorBulletin(getString(error.contains("insufficient_stars")
                                            ? R.string.CollectibleUsernameInsufficient
                                            : R.string.CollectibleUsernameUnavailable))
                                    .show();
                        }
                    });
                    if (listing != null) {
                        FlashBridge.buyMarketplaceListing(
                                listing.optString("id", ""), afterBuy);
                    } else {
                        FlashBridge.buyCollectibleUsername(name, afterBuy);
                    }
                });
                builder.setNegativeButton(getString(R.string.Cancel), null);
                builder.show();
            });
        } else if (mine && listing != null) {
            button.setText(getString(R.string.CollectibleUsernameUnlist), false);
            button.setOnClickListener(v -> {
                FlashBridge.cancelMarketplaceListing(
                        listing.optString("id", ""), name,
                        error -> AndroidUtilities.runOnUIThread(() -> {
                            BulletinFactory.of(sheet.getContainer(), resourcesProvider)
                                    .createSimpleBulletin(R.drawable.msg_premium_badge,
                                            getString(error == null
                                                    ? R.string.CollectibleUsernameUnlisted
                                                    : R.string.CollectibleUsernameUnavailable))
                                    .show();
                            if (error == null) sheet.dismiss();
                        }));
            });
        } else if (mine && marketplaceEnabled
                && "premium".equals(serverKind)
                && "owned".equals(serverStatus)) {
            button.setText(getString(R.string.CollectibleUsernameSell), false);
            button.setOnClickListener(v -> {
                long minPrice = serverInfo.optLong(
                        "marketplace_min_price_stars", 10);
                long maxPrice = serverInfo.optLong(
                        "marketplace_max_price_stars", 1000000);
                EditText priceInput = new EditText(context);
                priceInput.setInputType(InputType.TYPE_CLASS_NUMBER);
                priceInput.setHint(LocaleController.formatString(
                        R.string.CollectibleUsernameSellHint,
                        String.valueOf(minPrice),
                        String.valueOf(maxPrice)));
                AlertDialog.Builder builder = new AlertDialog.Builder(context, resourcesProvider);
                builder.setTitle(LocaleController.formatString(
                        R.string.CollectibleUsernameSellTitle, name));
                builder.setView(priceInput);
                builder.setPositiveButton(getString(R.string.CollectibleUsernameSell), (dialog, which) -> {
                    long price;
                    try {
                        price = Long.parseLong(
                                priceInput.getText().toString().trim());
                    } catch (Exception e) {
                        price = 0;
                    }
                    if (price < minPrice || price > maxPrice) {
                        BulletinFactory.of(sheet.getContainer(), resourcesProvider)
                                .createErrorBulletin(getString(R.string.CollectibleUsernameSellPriceInvalid))
                                .show();
                        return;
                    }
                    FlashBridge.listUsernameForSale(name, price,
                            error -> AndroidUtilities.runOnUIThread(() -> {
                                BulletinFactory.of(sheet.getContainer(), resourcesProvider)
                                        .createSimpleBulletin(R.drawable.msg_premium_badge,
                                                getString(error == null
                                                        ? R.string.CollectibleUsernameListed
                                                        : R.string.CollectibleUsernameUnavailable))
                                        .show();
                                if (error == null) sheet.dismiss();
                            }));
                });
                builder.setNegativeButton(getString(R.string.Cancel), null);
                builder.show();
            });
        } else {
            button.setText(getString(R.string.FragmentUsernameOpen), false);
            button.setOnClickListener(v -> {
                Browser.openUrl(context, info.url);
            });
        }
        layout.addView(button, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48, 6, 0, 6, 0));

        if (copy != null) {
            ButtonWithCounterView button2 = new ButtonWithCounterView(context, resourcesProvider).setRound().setNeutral();
            button2.setText(getString(type == TYPE_USERNAME ? R.string.FragmentUsernameCopy : R.string.FragmentPhoneCopy), false);
            button2.setOnClickListener(v -> {
                copy.run();
                sheet.dismiss();
            });
            layout.addView(button2, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48, 6, 6, 6, 0));
        }

        sheet.setCustomView(layout);
        sheet.show();
    }

}


